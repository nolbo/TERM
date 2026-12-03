//! Bounded TCP listener reports (40502) and host-CID-only TCP proxy (40504).
use std::collections::BTreeSet;
use std::fs::File;
use std::io::{self, Read, Write};
use std::mem::size_of;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, Shutdown, SocketAddr, TcpStream};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::{Arc, atomic::{AtomicU64, AtomicUsize, Ordering}};
use std::thread;
use std::time::{Duration, Instant};

const REPORT_PORT: u32 = 40_502;
const PROXY_PORT: u32 = 40_504;
const MAGIC: u32 = 0x4450_5459;
const MAX_ENDPOINTS: usize = 128;
const MAX_CONNECTIONS: usize = 64;
/// A proxied stream is closed only when neither direction moved data for this long.
const IDLE_TIMEOUT: Duration = Duration::from_secs(300);
/// Per-read wake-up used to re-check the shared idle clock.
const IDLE_POLL: Duration = Duration::from_secs(15);
#[repr(C)]
struct SockaddrVm { family: nix::libc::sa_family_t, reserved: u16, port: u32, cid: u32, zero: [u8; 4] }
#[derive(Clone, Debug, Eq, PartialEq, Ord, PartialOrd)]
struct Endpoint { address: IpAddr, port: u16 }

fn main() -> io::Result<()> {
    // Never advertise a proxy that failed to bind.
    let proxy = bind_vsock(PROXY_PORT)?;
    thread::spawn(move || serve_proxy(proxy));
    let reporter = bind_vsock(REPORT_PORT)?;
    loop {
        if let Ok(mut host) = accept_host(&reporter) { let _ = report_loop(&mut host); }
        thread::sleep(Duration::from_secs(2));
    }
}
fn bind_vsock(port: u32) -> io::Result<OwnedFd> {
    let raw = unsafe { nix::libc::socket(nix::libc::AF_VSOCK, nix::libc::SOCK_STREAM | nix::libc::SOCK_CLOEXEC, 0) };
    if raw < 0 { return Err(io::Error::last_os_error()); }
    let socket = unsafe { OwnedFd::from_raw_fd(raw) };
    let address = SockaddrVm { family: nix::libc::AF_VSOCK as _, reserved: 0, port, cid: u32::MAX, zero: [0; 4] };
    if unsafe { nix::libc::bind(socket.as_raw_fd(), &address as *const _ as *const nix::libc::sockaddr, size_of::<SockaddrVm>() as _) } < 0 { return Err(io::Error::last_os_error()); }
    if unsafe { nix::libc::listen(socket.as_raw_fd(), 16) } < 0 { return Err(io::Error::last_os_error()); }
    Ok(socket)
}
fn accept_host(listener: &OwnedFd) -> io::Result<File> {
    let mut peer = SockaddrVm { family: 0, reserved: 0, port: 0, cid: 0, zero: [0; 4] };
    let mut len = size_of::<SockaddrVm>() as nix::libc::socklen_t;
    let client = unsafe { nix::libc::accept4(listener.as_raw_fd(), &mut peer as *mut _ as *mut nix::libc::sockaddr, &mut len, nix::libc::SOCK_CLOEXEC) };
    if client < 0 { return Err(io::Error::last_os_error()); }
    let file = unsafe { File::from_raw_fd(client) };
    if peer.cid != 2 { return Err(io::Error::new(io::ErrorKind::PermissionDenied, "untrusted peer")); }
    Ok(file)
}
fn report_loop(host: &mut File) -> io::Result<()> {
    socket_timeout(host, 5)?;
    let mut previous = BTreeSet::new();
    let mut initial = true;
    let mut interval = ReportInterval::default();
    loop {
        // An unreadable table is unknown, never a fabricated listener-close snapshot.
        let observed = listening_endpoints()?;
        // Keep already reported listeners until they actually disappear. A newly
        // lower-sorted endpoint must not turn the reporting limit into a false close.
        let mut current: BTreeSet<_> = previous.intersection(&observed).cloned().collect();
        for endpoint in &observed {
            if current.len() >= MAX_ENDPOINTS { break; }
            current.insert(endpoint.clone());
        }
        let changed = initial || current != previous;
        if initial { send(host, &[5, 1])?; }
        for endpoint in current.difference(&previous) { send_endpoint(host, 3, endpoint)?; }
        for endpoint in previous.difference(&current) { send_endpoint(host, 4, endpoint)?; }
        // Exact legacy events let old hosts continue to consume their original wire format.
        let old_ports: BTreeSet<_> = previous.iter().map(|e| e.port).collect();
        let new_ports: BTreeSet<_> = current.iter().map(|e| e.port).collect();
        for port in new_ports.difference(&old_ports) { send(host, &[1, (port >> 8) as u8, *port as u8, 0, 0])?; }
        for port in old_ports.difference(&new_ports) { send(host, &[2, (port >> 8) as u8, *port as u8])?; }
        if initial { send(host, &[6])?; initial = false; }
        previous = current;
        wait_for_scan(host, interval.next(changed))?;
    }
}
fn wait_for_scan(host: &impl AsRawFd, interval: Duration) -> io::Result<()> {
    // Sleep without rescanning /proc, but immediately retire a closed host link.
    let mut descriptor = nix::libc::pollfd { fd: host.as_raw_fd(), events: nix::libc::POLLIN, revents: 0 };
    loop {
        let result = unsafe { nix::libc::poll(&mut descriptor, 1, interval.as_millis() as i32) };
        if result == 0 { return Ok(()); }
        if result > 0 { return Err(io::Error::from(io::ErrorKind::UnexpectedEof)); }
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::Interrupted { return Err(error); }
    }
}

#[derive(Default)]
struct ReportInterval(u64);
impl ReportInterval {
    fn next(&mut self, changed: bool) -> Duration {
        self.0 = if changed { 2 } else { (self.0.max(2) * 2).min(10) };
        Duration::from_secs(self.0)
    }
}

fn listening_endpoints() -> io::Result<BTreeSet<Endpoint>> {
    let mut endpoints = BTreeSet::new();
    for (path, ipv6) in [("/proc/net/tcp", false), ("/proc/net/tcp6", true)] {
        let contents = match std::fs::read_to_string(path) {
            Ok(value) => value,
            Err(error) if ipv6 && error.kind() == io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error),
        };
        endpoints.extend(contents.lines().skip(1).filter_map(|line| parse(line, ipv6)));
    }
    Ok(endpoints)
}
fn parse(line: &str, ipv6: bool) -> Option<Endpoint> {
    let fields: Vec<_> = line.split_whitespace().collect();
    if fields.get(3)? != &"0A" { return None; }
    let (address, port) = fields.get(1)?.split_once(':')?;
    let port = u16::from_str_radix(port, 16).ok()?;
    if port == 0 { return None; }
    let address = if ipv6 {
        if address.len() != 32 { return None; }
        let mut bytes = [0u8; 16];
        for index in 0..4 { bytes[index*4..index*4+4].copy_from_slice(&u32::from_str_radix(&address[index*8..index*8+8], 16).ok()?.to_le_bytes()); }
        IpAddr::V6(Ipv6Addr::from(bytes))
    } else {
        if address.len() != 8 { return None; }
        IpAddr::V4(Ipv4Addr::from(u32::from_str_radix(address, 16).ok()?.to_le_bytes()))
    };
    Some(Endpoint { address, port })
}
fn send_endpoint(host: &mut File, kind: u8, endpoint: &Endpoint) -> io::Result<()> {
    let address = endpoint.address.to_string();
    let mut payload = vec![kind, (endpoint.port >> 8) as u8, endpoint.port as u8, address.len() as u8];
    payload.extend_from_slice(address.as_bytes());
    if kind == 3 { payload.extend_from_slice(&[0, 0]); }
    send(host, &payload)
}
fn send(host: &mut File, payload: &[u8]) -> io::Result<()> {
    let mut frame = Vec::with_capacity(24 + payload.len());
    frame.extend_from_slice(&MAGIC.to_be_bytes()); frame.extend_from_slice(&1u16.to_be_bytes());
    frame.extend_from_slice(&[4, 3]); frame.extend_from_slice(&[0; 4]); frame.extend_from_slice(&0u64.to_be_bytes());
    frame.extend_from_slice(&(payload.len() as u32).to_be_bytes()); frame.extend_from_slice(payload);
    host.write_all(&frame)?; host.flush()
}
fn socket_timeout(file: &File, seconds: i64) -> io::Result<()> {
    set_socket_option_timeout(file, nix::libc::SO_RCVTIMEO, seconds)?;
    set_socket_option_timeout(file, nix::libc::SO_SNDTIMEO, seconds)
}
fn set_socket_option_timeout(file: &File, option: nix::libc::c_int, seconds: i64) -> io::Result<()> {
    let value = nix::libc::timeval { tv_sec: seconds, tv_usec: 0 };
    if unsafe { nix::libc::setsockopt(file.as_raw_fd(), nix::libc::SOL_SOCKET, option,
        &value as *const _ as *const _, size_of::<nix::libc::timeval>() as _) } < 0 { return Err(io::Error::last_os_error()); }
    Ok(())
}
/// Last time either direction of one proxied stream moved data.
struct Activity { start: Instant, last_millis: AtomicU64 }
impl Activity {
    fn new() -> Self { Self { start: Instant::now(), last_millis: AtomicU64::new(0) } }
    fn touch(&self) { self.last_millis.store(self.start.elapsed().as_millis() as u64, Ordering::Release); }
    fn idle(&self) -> Duration {
        Duration::from_millis(self.start.elapsed().as_millis() as u64)
            .saturating_sub(Duration::from_millis(self.last_millis.load(Ordering::Acquire)))
    }
}
/// Copies until EOF. A read timeout ends the copy only when the whole stream,
/// not just this direction, has been idle, so long one-directional transfers survive.
fn pump(source: &mut impl Read, sink: &mut impl Write, activity: &Activity, idle_limit: Duration) -> io::Result<u64> {
    let mut buffer = [0u8; 16 * 1024];
    let mut total = 0u64;
    loop {
        match source.read(&mut buffer) {
            Ok(0) => return Ok(total),
            Ok(count) => {
                activity.touch();
                sink.write_all(&buffer[..count])?;
                activity.touch();
                total += count as u64;
            }
            Err(error) if matches!(error.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {
                if activity.idle() >= idle_limit { return Err(error); }
            }
            Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
            Err(error) => return Err(error),
        }
    }
}
fn serve_proxy(listener: OwnedFd) {
    let active = Arc::new(AtomicUsize::new(0));
    loop {
        if let Ok(host) = accept_host(&listener) {
            if active.fetch_update(Ordering::AcqRel, Ordering::Acquire,
                |value| (value < MAX_CONNECTIONS).then_some(value + 1)).is_err() { continue; }
            let active = active.clone();
            thread::spawn(move || { let _ = proxy(host); active.fetch_sub(1, Ordering::AcqRel); });
        } else { thread::sleep(Duration::from_millis(100)); }
    }
}
fn read_target(host: &mut impl Read) -> io::Result<Endpoint> {
    let invalid = || io::Error::new(io::ErrorKind::InvalidInput, "invalid proxy target");
    let mut header = [0; 4]; host.read_exact(&mut header)?;
    if header[0] != 1 || !(2..=45).contains(&header[3]) { return Err(invalid()); }
    let port = u16::from_be_bytes([header[1], header[2]]);
    let mut encoded = vec![0; header[3] as usize]; host.read_exact(&mut encoded)?;
    let text = std::str::from_utf8(&encoded).map_err(|_| invalid())?;
    let address = text.parse::<IpAddr>().map_err(|_| invalid())?;
    if port == 0 { return Err(invalid()); }
    Ok(Endpoint { address, port })
}
fn local_target(endpoint: &Endpoint) -> SocketAddr {
    let address = match endpoint.address {
        IpAddr::V4(value) if value.is_unspecified() => IpAddr::V4(Ipv4Addr::LOCALHOST),
        IpAddr::V6(value) if value.is_unspecified() => IpAddr::V6(Ipv6Addr::LOCALHOST),
        value => value,
    };
    SocketAddr::new(address, endpoint.port)
}
fn proxy(mut host: File) -> io::Result<()> {
    socket_timeout(&host, 5)?;
    let endpoint = read_target(&mut host)?;
    // Never becomes an arbitrary guest-network connection API.
    if !listening_endpoints()?.contains(&endpoint) {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "target is not an observed local listener"));
    }
    let mut tcp = TcpStream::connect_timeout(&local_target(&endpoint), Duration::from_secs(3))?;
    tcp.set_read_timeout(Some(IDLE_POLL))?;
    tcp.set_write_timeout(Some(IDLE_TIMEOUT))?;
    set_socket_option_timeout(&host, nix::libc::SO_RCVTIMEO, IDLE_POLL.as_secs() as i64)?;
    set_socket_option_timeout(&host, nix::libc::SO_SNDTIMEO, IDLE_TIMEOUT.as_secs() as i64)?;
    let activity = Arc::new(Activity::new());
    let mut upload_host = host.try_clone()?;
    let mut upload_tcp = tcp.try_clone()?;
    let upload_activity = activity.clone();
    let upload = thread::spawn(move || {
        let result = pump(&mut upload_host, &mut upload_tcp, &upload_activity, IDLE_TIMEOUT);
        let _ = upload_tcp.shutdown(if result.is_ok() { Shutdown::Write } else { Shutdown::Both });
    });
    let result = pump(&mut tcp, &mut host, &activity, IDLE_TIMEOUT);
    let _ = tcp.shutdown(Shutdown::Both);
    unsafe { nix::libc::shutdown(host.as_raw_fd(), nix::libc::SHUT_RDWR); }
    let _ = upload.join();
    result.map(|_| ())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn parses_ipv4_ipv6_and_ignores_non_listeners() {
        assert_eq!(parse("0: 0100007F:1F40 00000000:0000 0A", false), Some(Endpoint { address: "127.0.0.1".parse().unwrap(), port: 8000 }));
        assert_eq!(parse("0: 00000000000000000000000001000000:01BB 0:0 0A", true), Some(Endpoint { address: "::1".parse().unwrap(), port: 443 }));
        assert!(parse("0: 0100007F:1F40 0:0 01", false).is_none());
        assert!(parse("garbage", true).is_none());
        assert!(parse("0: 00000000:0000 0:0 0A", false).is_none());
    }
    #[test] fn proxy_header_rejects_uris_and_truncation() {
        for address in ["intent:x", "example.com", "127.0.0.1/path", "::1%eth0"] {
            let mut encoded = vec![1, 0x1f, 0x40, address.len() as u8]; encoded.extend_from_slice(address.as_bytes());
            assert!(read_target(&mut encoded.as_slice()).is_err());
        }
        assert!(read_target(&mut [1, 0, 80, 9].as_slice()).is_err());
        assert_eq!(local_target(&Endpoint { address: "::".parse().unwrap(), port: 80 }), "[::1]:80".parse().unwrap());
    }
    #[test] fn reports_exact_v1_legacy_and_extended_envelope() {
        let temp = std::env::temp_dir().join(format!("term-port-{}", std::process::id()));
        let mut file = File::create(&temp).unwrap();
        send_endpoint(&mut file, 3, &Endpoint { address: "127.0.0.1".parse().unwrap(), port: 8000 }).unwrap();
        let bytes = std::fs::read(&temp).unwrap();
        assert_eq!(&bytes[0..8], &[0x44, 0x50, 0x54, 0x59, 0, 1, 4, 3]);
        assert_eq!(&bytes[24..], &[3, 0x1f, 0x40, 9, b'1', b'2', b'7', b'.', b'0', b'.', b'0', b'.', b'1', 0, 0]);
        std::fs::remove_file(temp).unwrap();
    }
    #[test] fn one_directional_stream_survives_idle_reverse_direction() {
        let (mut quiet, quiet_peer) = std::os::unix::net::UnixStream::pair().unwrap();
        let (mut busy, mut busy_peer) = std::os::unix::net::UnixStream::pair().unwrap();
        quiet.set_read_timeout(Some(Duration::from_millis(20))).unwrap();
        busy.set_read_timeout(Some(Duration::from_millis(20))).unwrap();
        let activity = Arc::new(Activity::new());
        let limit = Duration::from_millis(200);
        let writer = thread::spawn(move || {
            for _ in 0..10 { busy_peer.write_all(b"x").unwrap(); thread::sleep(Duration::from_millis(50)); }
        });
        let quiet_activity = activity.clone();
        let quiet_side = thread::spawn(move || {
            let begin = Instant::now();
            let result = pump(&mut quiet, &mut io::sink(), &quiet_activity, limit);
            (result.is_err(), begin.elapsed())
        });
        assert_eq!(pump(&mut busy, &mut io::sink(), &activity, limit).unwrap(), 10);
        writer.join().unwrap();
        let (timed_out, elapsed) = quiet_side.join().unwrap();
        assert!(timed_out);
        // The quiet direction outlived its own 200 ms idle window while the other side was active.
        assert!(elapsed >= Duration::from_millis(500), "{elapsed:?}");
        drop(quiet_peer);
    }
}

#[cfg(test)]
mod reporting_interval_tests {
    use super::*;
    #[test]
    fn idle_scan_wait_observes_host_close_without_waiting_for_the_next_scan() {
        let (host, peer) = std::os::unix::net::UnixStream::pair().unwrap();
        let (ready, started) = std::sync::mpsc::channel();
        let worker = thread::spawn(move || {
            ready.send(()).unwrap();
            let begin = std::time::Instant::now();
            assert!(wait_for_scan(&host, Duration::from_secs(10)).is_err());
            assert!(begin.elapsed() < Duration::from_secs(2));
        });
        started.recv().unwrap(); drop(peer); worker.join().unwrap();
    }
    #[test]
    fn idle_scans_back_off_but_a_change_restores_fast_detection() {
        let mut interval = ReportInterval::default();
        assert_eq!(interval.next(true).as_secs(), 2);
        assert_eq!(interval.next(false).as_secs(), 4);
        assert_eq!(interval.next(false).as_secs(), 8);
        for _ in 0..10 { assert_eq!(interval.next(false).as_secs(), 10); }
        assert_eq!(interval.next(true).as_secs(), 2);
    }
}
