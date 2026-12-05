// netblast: UDP sender with optional pacing, and UDP receiver that reports rate.
// netblast send <addr:port> <iface_scope> <count> <size> [pps]   (scope: ifindex via /sys; addr like fe80::..)
// netblast recv <port> <seconds>
use std::net::{UdpSocket, SocketAddrV6, Ipv6Addr};
use std::time::{Duration, Instant};
fn main() {
    let a: Vec<String> = std::env::args().collect();
    match a.get(1).map(|s| s.as_str()) {
        Some("send") => {
            let ip: Ipv6Addr = a[2].parse().unwrap();
            let port: u16 = a[3].parse().unwrap();
            let scope: u32 = a[4].parse().unwrap();
            let count: u64 = a[5].parse().unwrap();
            let size: usize = a[6].parse().unwrap();
            let pps: f64 = a.get(7).map(|s| s.parse().unwrap()).unwrap_or(0.0);
            let s = UdpSocket::bind("[::]:0").unwrap();
            let dst = SocketAddrV6::new(ip, port, 0, scope);
            let mut buf = vec![0u8; size];
            let t0 = Instant::now();
            for i in 0..count {
                buf[..8].copy_from_slice(&i.to_be_bytes());
                loop {
                    match s.send_to(&buf, dst) { Ok(_) => break, Err(e) if e.kind()==std::io::ErrorKind::WouldBlock || e.raw_os_error()==Some(105) => std::thread::sleep(Duration::from_micros(200)), Err(e) => { eprintln!("send err {e}"); return; } }
                }
                if pps > 0.0 {
                    let due = Duration::from_secs_f64((i + 1) as f64 / pps);
                    if let Some(w) = due.checked_sub(t0.elapsed()) { std::thread::sleep(w); }
                }
            }
            let el = t0.elapsed().as_secs_f64();
            println!("sent {} x {}B in {:.2}s = {:.0} KB/s", count, size, el, count as f64 * size as f64 / el / 1024.0);
        }
        Some("recv") => {
            let port: u16 = a[2].parse().unwrap();
            let secs: f64 = a[3].parse().unwrap();
            let s = UdpSocket::bind(format!("[::]:{port}")).unwrap();
            s.set_read_timeout(Some(Duration::from_millis(500))).unwrap();
            let mut buf = vec![0u8; 65536];
            let (mut n, mut bytes, mut max_seq) = (0u64, 0u64, 0u64);
            let mut first: Option<Instant> = None; let mut last = Instant::now();
            let end = Instant::now() + Duration::from_secs_f64(secs);
            while Instant::now() < end {
                if let Ok((l, _)) = s.recv_from(&mut buf) {
                    if first.is_none() { first = Some(Instant::now()); }
                    last = Instant::now(); n += 1; bytes += l as u64;
                    if l >= 8 { let q = u64::from_be_bytes(buf[..8].try_into().unwrap()); if q > max_seq { max_seq = q; } }
                } else if first.is_some() && last.elapsed() > Duration::from_secs(3) { break; }
            }
            let dur = first.map(|f| last.duration_since(f).as_secs_f64()).unwrap_or(0.0);
            println!("recv {} dgrams {} B in {:.2}s = {:.0} KB/s, max_seq {} (loss vs max_seq {:.0}%)", n, bytes, dur, bytes as f64 / dur.max(0.001) / 1024.0, max_seq, if max_seq>0 {100.0-100.0*n as f64/(max_seq+1) as f64} else {0.0});
        }
        _ => eprintln!("usage"),
    }
}
