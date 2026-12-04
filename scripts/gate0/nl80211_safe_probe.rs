use std::collections::HashMap;
use std::env;
use std::io;
use std::process;
use std::thread;
use std::time::{Duration, Instant};

const AF_NETLINK: i32 = 16;
const SOCK_RAW: i32 = 3;
const NETLINK_GENERIC: i32 = 16;
const SOL_SOCKET: i32 = 1;
const SO_RCVTIMEO: i32 = 20;

const NLM_F_REQUEST: u16 = 0x01;
const NLM_F_ACK: u16 = 0x04;
const NLM_F_DUMP: u16 = 0x300;
const NLMSG_ERROR: u16 = 2;
const NLMSG_DONE: u16 = 3;

const GENL_ID_CTRL: u16 = 0x10;
const CTRL_CMD_GETFAMILY: u8 = 3;
const CTRL_ATTR_FAMILY_ID: u16 = 1;
const CTRL_ATTR_FAMILY_NAME: u16 = 2;

const NL80211_CMD_GET_INTERFACE: u8 = 5;
const NL80211_CMD_FRAME: u8 = 59;

const NL80211_ATTR_WIPHY: u16 = 1;
const NL80211_ATTR_IFINDEX: u16 = 3;
const NL80211_ATTR_IFNAME: u16 = 4;
const NL80211_ATTR_IFTYPE: u16 = 5;
const NL80211_ATTR_MAC: u16 = 6;
const NL80211_ATTR_WIPHY_FREQ: u16 = 38;
const NL80211_ATTR_FRAME: u16 = 51;
const NL80211_ATTR_DURATION: u16 = 87;
const NL80211_ATTR_OFFCHANNEL_TX_OK: u16 = 108;
const NL80211_ATTR_DONT_WAIT_FOR_ACK: u16 = 142;
const NL80211_ATTR_WDEV: u16 = 153;

const AWDL_BSSID: [u8; 6] = [0x00, 0x25, 0x00, 0xFF, 0x94, 0x73];
const BCAST_MAC: [u8; 6] = [0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF];

#[repr(C)]
struct SockAddrNl {
    nl_family: u16,
    nl_pad: u16,
    nl_pid: u32,
    nl_groups: u32,
}

#[repr(C)]
struct TimeVal {
    tv_sec: i64,
    tv_usec: i64,
}

extern "C" {
    fn socket(domain: i32, ty: i32, protocol: i32) -> i32;
    fn bind(sockfd: i32, addr: *const SockAddrNl, addrlen: u32) -> i32;
    fn setsockopt(sockfd: i32, level: i32, optname: i32, optval: *const u8, optlen: u32) -> i32;
    fn send(sockfd: i32, buf: *const u8, len: usize, flags: i32) -> isize;
    fn recv(sockfd: i32, buf: *mut u8, len: usize, flags: i32) -> isize;
    fn close(fd: i32) -> i32;
}

fn nla_align(n: usize) -> usize {
    (n + 3) & !3
}

fn nla(attr_type: u16, payload: &[u8]) -> Vec<u8> {
    let length = 4 + payload.len();
    let pad = nla_align(length) - length;
    let mut out = Vec::with_capacity(length + pad);
    out.extend_from_slice(&(length as u16).to_ne_bytes());
    out.extend_from_slice(&attr_type.to_ne_bytes());
    out.extend_from_slice(payload);
    out.resize(length + pad, 0);
    out
}

fn nla_u32(attr_type: u16, val: u32) -> Vec<u8> {
    nla(attr_type, &val.to_ne_bytes())
}

fn nla_u64(attr_type: u16, val: u64) -> Vec<u8> {
    nla(attr_type, &val.to_ne_bytes())
}

fn nla_str(attr_type: u16, s: &str) -> Vec<u8> {
    let mut b = s.as_bytes().to_vec();
    b.push(0);
    nla(attr_type, &b)
}

fn nla_flag(attr_type: u16) -> Vec<u8> {
    nla(attr_type, &[])
}

fn parse_attrs(data: &[u8]) -> HashMap<u16, Vec<u8>> {
    let mut attrs = HashMap::new();
    let mut off = 0usize;
    while off + 4 <= data.len() {
        let length = u16::from_ne_bytes([data[off], data[off + 1]]) as usize;
        let attr_type = u16::from_ne_bytes([data[off + 2], data[off + 3]]) & 0x3FFF;
        if length < 4 || off + length > data.len() {
            break;
        }
        attrs.insert(attr_type, data[off + 4..off + length].to_vec());
        off += nla_align(length);
    }
    attrs
}

struct Iface {
    wiphy: Option<u32>,
    ifindex: Option<u32>,
    wdev: Option<u64>,
    ifname: String,
    iftype: Option<u32>,
    mac: Option<[u8; 6]>,
    freq: Option<u32>,
}

struct Nl80211 {
    fd: i32,
    seq: u32,
    family_id: u16,
}

impl Drop for Nl80211 {
    fn drop(&mut self) {
        unsafe { close(self.fd) };
    }
}

impl Nl80211 {
    fn new() -> Self {
        let fd = unsafe { socket(AF_NETLINK, SOCK_RAW, NETLINK_GENERIC) };
        if fd < 0 {
            panic!("socket(AF_NETLINK) failed: {}", io::Error::last_os_error());
        }
        let addr = SockAddrNl {
            nl_family: AF_NETLINK as u16,
            nl_pad: 0,
            nl_pid: 0,
            nl_groups: 0,
        };
        if unsafe { bind(fd, &addr, std::mem::size_of::<SockAddrNl>() as u32) } < 0 {
            panic!("bind(AF_NETLINK) failed: {}", io::Error::last_os_error());
        }
        let tv = TimeVal { tv_sec: 3, tv_usec: 0 };
        unsafe {
            setsockopt(
                fd,
                SOL_SOCKET,
                SO_RCVTIMEO,
                &tv as *const TimeVal as *const u8,
                std::mem::size_of::<TimeVal>() as u32,
            );
        }
        let mut nl = Self { fd, seq: 1, family_id: 0 };
        nl.family_id = nl.resolve_family("nl80211");
        nl
    }

    fn next_seq(&mut self) -> u32 {
        let s = self.seq;
        self.seq += 1;
        s
    }

    fn request(
        &mut self,
        family: u16,
        cmd: u8,
        attrs: &[u8],
        dump: bool,
    ) -> (i32, Vec<(u8, HashMap<u16, Vec<u8>>)>) {
        let seq = self.next_seq();
        let mut payload = Vec::with_capacity(4 + attrs.len());
        payload.push(cmd);
        payload.push(1);
        payload.extend_from_slice(&0u16.to_ne_bytes());
        payload.extend_from_slice(attrs);

        let flags = NLM_F_REQUEST | if dump { NLM_F_DUMP } else { NLM_F_ACK };
        let nl_len = (16 + payload.len()) as u32;
        let mut msg = Vec::with_capacity(nl_len as usize);
        msg.extend_from_slice(&nl_len.to_ne_bytes());
        msg.extend_from_slice(&family.to_ne_bytes());
        msg.extend_from_slice(&flags.to_ne_bytes());
        msg.extend_from_slice(&seq.to_ne_bytes());
        msg.extend_from_slice(&0u32.to_ne_bytes());
        msg.extend_from_slice(&payload);

        let n = unsafe { send(self.fd, msg.as_ptr(), msg.len(), 0) };
        if n < 0 {
            panic!("send() failed: {}", io::Error::last_os_error());
        }

        let mut replies = Vec::new();
        let mut buf = vec![0u8; 65536];
        loop {
            let r = unsafe { recv(self.fd, buf.as_mut_ptr(), buf.len(), 0) };
            if r <= 0 {
                let e = io::Error::last_os_error().raw_os_error().unwrap_or(11);
                return (e, replies);
            }
            let r = r as usize;
            let mut off = 0usize;
            while off + 16 <= r {
                let mlen = u32::from_ne_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]]) as usize;
                let mtype = u16::from_ne_bytes([buf[off + 4], buf[off + 5]]);
                if mlen < 16 || off + mlen > r {
                    break;
                }
                let body = &buf[off + 16..off + mlen];
                off += nla_align(mlen);
                if mtype == NLMSG_ERROR {
                    let err = i32::from_ne_bytes([body[0], body[1], body[2], body[3]]);
                    return (if err < 0 { -err } else { 0 }, replies);
                }
                if mtype == NLMSG_DONE {
                    return (0, replies);
                }
                if body.len() >= 4 {
                    let rcmd = body[0];
                    replies.push((rcmd, parse_attrs(&body[4..])));
                }
            }
        }
    }

    fn resolve_family(&mut self, name: &str) -> u16 {
        let attr = nla_str(CTRL_ATTR_FAMILY_NAME, name);
        let (err, replies) = self.request(GENL_ID_CTRL, CTRL_CMD_GETFAMILY, &attr, false);
        if err != 0 || replies.is_empty() {
            panic!("Failed to resolve genl family {}: err={}", name, err);
        }
        let b = &replies[0].1[&CTRL_ATTR_FAMILY_ID];
        u16::from_ne_bytes([b[0], b[1]])
    }

    fn list_interfaces(&mut self) -> Vec<Iface> {
        let (err, replies) = self.request(self.family_id, NL80211_CMD_GET_INTERFACE, &[], true);
        if err != 0 {
            panic!("GET_INTERFACE failed: err={}", err);
        }
        let mut out = Vec::new();
        for (_, attrs) in replies {
            let get_u32 = |k: u16| attrs.get(&k).and_then(|v| v.get(0..4)).map(|b| u32::from_ne_bytes([b[0], b[1], b[2], b[3]]));
            let get_u64 = |k: u16| attrs.get(&k).and_then(|v| v.get(0..8)).map(|b| u64::from_ne_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]));
            let ifname = attrs
                .get(&NL80211_ATTR_IFNAME)
                .map(|v| {
                    let end = v.iter().position(|&c| c == 0).unwrap_or(v.len());
                    String::from_utf8_lossy(&v[..end]).to_string()
                })
                .unwrap_or_default();
            let mac = attrs.get(&NL80211_ATTR_MAC).and_then(|v| {
                if v.len() >= 6 {
                    Some([v[0], v[1], v[2], v[3], v[4], v[5]])
                } else {
                    None
                }
            });
            out.push(Iface {
                wiphy: get_u32(NL80211_ATTR_WIPHY),
                ifindex: get_u32(NL80211_ATTR_IFINDEX),
                wdev: get_u64(NL80211_ATTR_WDEV),
                ifname,
                iftype: get_u32(NL80211_ATTR_IFTYPE),
                mac,
                freq: get_u32(NL80211_ATTR_WIPHY_FREQ),
            });
        }
        out
    }

    fn send_frame(
        &mut self,
        ifindex: Option<u32>,
        wdev: Option<u64>,
        freq: u32,
        frame: &[u8],
        wait_ms: u32,
        offchan: bool,
        no_ack: bool,
    ) -> i32 {
        let mut attrs = Vec::new();
        if let Some(w) = wdev {
            attrs.extend_from_slice(&nla_u64(NL80211_ATTR_WDEV, w));
        } else if let Some(idx) = ifindex {
            attrs.extend_from_slice(&nla_u32(NL80211_ATTR_IFINDEX, idx));
        }
        attrs.extend_from_slice(&nla_u32(NL80211_ATTR_WIPHY_FREQ, freq));
        attrs.extend_from_slice(&nla(NL80211_ATTR_FRAME, frame));
        if wait_ms > 0 {
            attrs.extend_from_slice(&nla_u32(NL80211_ATTR_DURATION, wait_ms));
        }
        if offchan {
            attrs.extend_from_slice(&nla_flag(NL80211_ATTR_OFFCHANNEL_TX_OK));
        }
        if no_ack {
            attrs.extend_from_slice(&nla_flag(NL80211_ATTR_DONT_WAIT_FOR_ACK));
        }
        let (err, _) = self.request(self.family_id, NL80211_CMD_FRAME, &attrs, false);
        err
    }
}

fn hex(s: &str) -> Vec<u8> {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for i in (0..bytes.len()).step_by(2) {
        let h = std::str::from_utf8(&bytes[i..i + 2]).unwrap();
        out.push(u8::from_str_radix(h, 16).unwrap());
    }
    out
}

fn tlv(t: u8, body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(3 + body.len());
    out.push(t);
    out.extend_from_slice(&(body.len() as u16).to_le_bytes());
    out.extend_from_slice(body);
    out
}

fn build_awdl_action_psf(src_mac: [u8; 6], seq_num: u16, start: Instant) -> Vec<u8> {
    let fc: u16 = 0x00D0;
    let dur: u16 = 0;
    let seq_ctrl: u16 = (seq_num & 0x0FFF) << 4;
    let mut hdr = Vec::with_capacity(24);
    hdr.extend_from_slice(&fc.to_le_bytes());
    hdr.extend_from_slice(&dur.to_le_bytes());
    hdr.extend_from_slice(&BCAST_MAC);
    hdr.extend_from_slice(&src_mac);
    hdr.extend_from_slice(&AWDL_BSSID);
    hdr.extend_from_slice(&seq_ctrl.to_le_bytes());

    let ts = (start.elapsed().as_micros() & 0xFFFFFFFF) as u32;
    let slots: [u8; 16] = [44, 44, 149, 0, 0, 0, 0, 44, 6, 44, 149, 44, 0, 0, 0, 44];
    let chflag = |c: u8| -> u8 {
        match c {
            6 => 0x2B,
            44 | 149 => 0x1D,
            _ => 0x00,
        }
    };
    let mut chanseq = vec![15, 1, 0, 3, 0xFF, 0xFF];
    for c in slots {
        chanseq.push(chflag(c));
        chanseq.push(c);
    }

    let mut sync_params = Vec::new();
    sync_params.push(6);
    sync_params.extend_from_slice(&0u16.to_le_bytes());
    sync_params.push(6);
    sync_params.push(0);
    sync_params.extend_from_slice(&16u16.to_le_bytes());
    sync_params.extend_from_slice(&110u16.to_le_bytes());
    sync_params.extend_from_slice(&0x1000u16.to_le_bytes());
    sync_params.extend_from_slice(&16u16.to_le_bytes());
    sync_params.extend_from_slice(&16u16.to_le_bytes());
    sync_params.extend_from_slice(&0u16.to_le_bytes());
    sync_params.extend_from_slice(&[3, 3, 3, 3]);
    sync_params.extend_from_slice(&src_mac);
    sync_params.extend_from_slice(&[4, 0]);
    sync_params.extend_from_slice(&0u16.to_le_bytes());
    sync_params.extend_from_slice(&0u16.to_le_bytes());
    sync_params.extend_from_slice(&chanseq);
    sync_params.extend_from_slice(&[0, 0]);

    let mut election_v1 = vec![0, 0, 0, 0, 0];
    election_v1.extend_from_slice(&src_mac);
    election_v1.extend_from_slice(&510u32.to_le_bytes());
    election_v1.extend_from_slice(&510u32.to_le_bytes());
    election_v1.extend_from_slice(&[0, 0]);

    let service = hex("0000008800b02008000120020441");

    let mut election_v2 = Vec::new();
    election_v2.extend_from_slice(&src_mac);
    election_v2.extend_from_slice(&src_mac);
    for v in [10u32, 0, 510, 510, 0, 0, 10] {
        election_v2.extend_from_slice(&v.to_le_bytes());
    }

    let mut datapath = hex("239f43410007000000000000000000");
    datapath.extend_from_slice(&src_mac);
    datapath.extend_from_slice(&hex("0400000000007d190000320e00000000000048720000f6240000"));

    let htcap = hex("00006f881bffff00000000000000009600010000");
    let vhtcap = hex("bf0c76f0b113faff0000faff0020");
    let version = [0x10u8, 0x08];
    let tlv33 = hex("0100000005860100000000000000");

    let mut chanseq18 = chanseq.clone();
    chanseq18.extend_from_slice(&[0, 0, 0]);

    let mut awdl_body = vec![8, 0x10, 0, 0];
    awdl_body.extend_from_slice(&ts.to_le_bytes());
    awdl_body.extend_from_slice(&ts.to_le_bytes());
    awdl_body.extend_from_slice(&tlv(4, &sync_params));
    awdl_body.extend_from_slice(&tlv(18, &chanseq18));
    awdl_body.extend_from_slice(&tlv(5, &election_v1));
    awdl_body.extend_from_slice(&tlv(6, &service));
    awdl_body.extend_from_slice(&tlv(24, &election_v2));
    awdl_body.extend_from_slice(&tlv(12, &datapath));
    awdl_body.extend_from_slice(&tlv(7, &htcap));
    awdl_body.extend_from_slice(&tlv(17, &vhtcap));
    awdl_body.extend_from_slice(&tlv(21, &version));
    awdl_body.extend_from_slice(&tlv(33, &tlv33));

    let mut frame = hdr;
    frame.extend_from_slice(&[127, 0x00, 0x17, 0xF2]);
    frame.extend_from_slice(&awdl_body);
    frame
}

fn fmt_err(err: i32) -> String {
    if err == 0 {
        "OK (0)".to_string()
    } else {
        let name = match err {
            1 => "EPERM",
            2 => "ENOENT",
            11 => "EAGAIN",
            12 => "ENOMEM",
            13 => "EACCES",
            16 => "EBUSY",
            19 => "ENODEV",
            22 => "EINVAL",
            95 => "EOPNOTSUPP",
            100 => "ENETDOWN",
            107 => "ENOTCONN",
            _ => "UNKNOWN",
        };
        format!("ERR {} ({})", err, name)
    }
}

fn fmt_mac(m: [u8; 6]) -> String {
    format!("{:02x}:{:02x}:{:02x}:{:02x}:{:02x}:{:02x}", m[0], m[1], m[2], m[3], m[4], m[5])
}

fn main() {
    let args: Vec<String> = env::args().collect();
    let mut iface = "wlan0".to_string();
    let mut freqs_s = "5220,5745,2437".to_string();
    let mut count: u32 = 20;
    let mut mode = "list".to_string();
    let mut wait_ms: u32 = 0;
    let mut use_wdev = false;

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--iface" => { i += 1; iface = args[i].clone(); }
            "--freqs" => { i += 1; freqs_s = args[i].clone(); }
            "--count" => { i += 1; count = args[i].parse().unwrap(); }
            "--mode" => { i += 1; mode = args[i].clone(); }
            "--wait-ms" => { i += 1; wait_ms = args[i].parse().unwrap(); }
            "--use-wdev" => { use_wdev = true; }
            _ => {}
        }
        i += 1;
    }

    let mut nl = Nl80211::new();
    let ifaces = nl.list_interfaces();
    println!("=== Current nl80211 interfaces ===");
    let mut target: Option<&Iface> = None;
    for inf in &ifaces {
        let mac_s = inf.mac.map(fmt_mac).unwrap_or_else(|| "none".to_string());
        println!(
            "  wiphy={:?} ifindex={:?} wdev={:?} name={:?} type={:?} mac={} freq={:?}",
            inf.wiphy, inf.ifindex, inf.wdev, inf.ifname, inf.iftype, mac_s, inf.freq
        );
        if inf.ifname == iface {
            target = Some(inf);
        }
    }

    if mode == "list" {
        return;
    }

    let target = match target {
        Some(t) => t,
        None => {
            eprintln!("ERROR: interface {:?} not found", iface);
            process::exit(1);
        }
    };

    let src_mac = target.mac.expect("interface has no MAC");
    let freqs: Vec<u32> = freqs_s
        .split(',')
        .filter(|s| !s.is_empty())
        .map(|s| s.parse().unwrap())
        .collect();
    let start = Instant::now();

    println!(
        "\n=== Mode={} on {} (ifindex={:?} mac={}) ===",
        mode, iface, target.ifindex, fmt_mac(src_mac)
    );
    for freq in freqs {
        let mut ok = 0u32;
        let mut last_err = 0i32;
        for n in 0..count {
            let frame = build_awdl_action_psf(src_mac, (100 + n) as u16, start);
            let e = nl.send_frame(
                if use_wdev { None } else { target.ifindex },
                if use_wdev { target.wdev } else { None },
                freq,
                &frame,
                wait_ms,
                true,
                true,
            );
            last_err = e;
            if e == 0 {
                ok += 1;
            }
            thread::sleep(Duration::from_millis(40));
        }
        println!("  freq={} MHz | {}: {}/{} ({})", freq, mode, ok, count, fmt_err(last_err));
    }
}
