//! DNS-only VPN core for de-goop (DNSNet architecture, stripped down).
//!
//! Kotlin owns the `VpnService.Builder` (virtual address, `/32` routes to
//! per-upstream alias IPs, `addDisallowedApplication(gearhead)`), the
//! always-on/lockdown Device Owner policy and the reconnect loop. This crate
//! owns the hot path: read raw IP packets from the tun fd, parse DNS,
//! whitelist -> blocklist lookup, NXDOMAIN blocked answers, and UDP
//! forwarding of allowed queries to the real upstream. Only traffic
//! addressed to an alias IP is ever seen here; everything else bypasses the
//! tunnel entirely (the builder has no default route).
//!
//! Blocklist matching: exact host, then parent-domain walk
//! (`sub.example.com` checks `example.com`). Whitelisting is a suffix match
//! and always wins over the blocklist.

use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};

static STOPPED: AtomicBool = AtomicBool::new(false);
static ALLOW_DOT: AtomicBool = AtomicBool::new(false);
static BLOCKLIST: OnceLock<RwLock<HashSet<String>>> = OnceLock::new();
static TUN_WRITE_LOCK: Mutex<()> = Mutex::new(());
static NEXT_IP_ID: AtomicU16 = AtomicU16::new(1);
static JAVA_VM: OnceLock<JavaVM> = OnceLock::new();
static SERVICE_OBJ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

/// Mark a forwarding socket to bypass the VPN (VpnService.protect).
/// allowBypass() alone did not exempt Rust-created sockets in the field,
/// so every outbound socket is protected explicitly.
fn protect_socket(fd: i32) -> bool {
    let Some(vm) = JAVA_VM.get() else { return false; };
    let ptr = SERVICE_OBJ.load(Ordering::Relaxed);
    if ptr == 0 {
        return false;
    }
    // SAFETY: ptr is the VpnService jobject, kept alive for the loop's life.
    let service: JObject = unsafe { JObject::from_raw(ptr as *mut _) };
    let call = |env: &mut JNIEnv| -> bool {
        env.call_method(&service, "protect", "(I)Z", &[JValue::Int(fd)])
            .is_ok_and(|v| v.z().unwrap_or(false))
    };
    if let Ok(mut env) = vm.get_env() {
        return call(&mut env);
    }
    match vm.attach_current_thread() {
        Ok(mut guard) => call(&mut guard),
        Err(_) => false,
    }
}
static TRACE_LOCK: Mutex<()> = Mutex::new(());

static TRACE_BUF: OnceLock<Mutex<Vec<String>>> = OnceLock::new();
static TRACE_PATH: OnceLock<String> = OnceLock::new();
fn trace(msg: &str) {
    // In-memory ring buffer (read via nativeGetTrace) + filesDir sibling
    // of the heartbeat file, for on-device diagnostics.
    if let Ok(mut buf) = TRACE_BUF.get_or_init(|| Mutex::new(Vec::new())).lock() {
        buf.push(msg.to_string());
        if buf.len() > 3000 {
            let excess = buf.len() - 3000;
            buf.drain(0..excess);
        }
    }
    let Some(path) = TRACE_PATH.get() else { return; };
    let _guard = TRACE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    use std::io::Write as _;
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(path) {
        let _ = writeln!(f, "{}", msg);
    }
}

/// Domains that must never be blocked, even if the hosts file lists them
/// (Steven Black's `social` list blocks all of `whatsapp.*`). Suffix match.
const WHITELIST: &[&str] = &[
    "whatsapp.com",
    "whatsapp.net",
    "signal.org",
    "signal.art",
    "signal.group",
    "signal.link",
    "signal.me",
    "signal.tube",
    "signalmessenger.org",
    "signalmessenger.com",
];

/// Known DNS-over-HTTPS resolver and browser canary domains. Returning
/// NXDOMAIN keeps browsers and apps on the filtered local resolver.
const BLOCKED_DOH_DOMAINS: &[&str] = &[
    "dns.google",
    "dns.google.com",
    "cloudflare-dns.com",
    "chrome.cloudflare-dns.com",
    "mozilla.cloudflare-dns.com",
    "one.one.one.one",
    "dns.quad9.net",
    "dns9.quad9.net",
    "dns10.quad9.net",
    "dns11.quad9.net",
    "dns.nextdns.io",
    "doh.opendns.com",
    "doh.cleanbrowsing.org",
    "use-application-dns.net",
];

/// Static tracker/telemetry/ad domains missing from the Steven Black hosts
/// list (from the ad-blocker test report). Suffix match, never overwritten
/// by daily hosts refreshes.
const EXTRA_BLOCKED_DOMAINS: &[&str] = &[
    // FreshWorks
    "freshmarketer.com",
    // Bugsnag
    "api.bugsnag.com",
    "app.bugsnag.com",
    // Sentry
    "browser.sentry-cdn.com",
    "app.getsentry.com",
    // TikTok
    "log.byteoversea.com",
    // Yahoo
    "udcm.yahoo.com",
    "log.fc.yahoo.com",
    // Yandex
    "appmetrica.yandex.ru",
    "metrika.yandex.ru",
    // Xiaomi
    "data.mistat.india.xiaomi.com",
    "data.mistat.rus.xiaomi.com",
    // Huawei
    "metrics.data.hicloud.com",
    "metrics2.data.hicloud.com",
    "grs.hicloud.com",
    "logservice.hicloud.com",
    "logservice1.hicloud.com",
    "logbak.hicloud.com",
    // Apple
    "api-adservices.apple.com",
    "books-analytics-events.apple.com",
    // Samsung
    "analytics-api.samsunghealthcn.com",
];

fn blocklist() -> &'static RwLock<HashSet<String>> {
    BLOCKLIST.get_or_init(|| RwLock::new(HashSet::new()))
}

pub fn is_whitelisted(domain: &str) -> bool {
    WHITELIST
        .iter()
        .any(|w| domain == *w || domain.ends_with(&format!(".{w}")))
}

fn matches_suffix(domain: &str, list: &[&str]) -> bool {
    list.iter()
        .any(|d| domain == *d || domain.ends_with(&format!(".{d}")))
}

pub fn is_blocked(domain: &str) -> bool {
    let domain = domain.trim_end_matches('.').to_ascii_lowercase();
    if domain.is_empty() || is_whitelisted(&domain) {
        return false;
    }
    if matches_suffix(&domain, BLOCKED_DOH_DOMAINS) || matches_suffix(&domain, EXTRA_BLOCKED_DOMAINS) {
        return true;
    }
    let guard = blocklist().read().unwrap_or_else(|e| e.into_inner());
    let mut cur = domain.as_str();
    loop {
        if guard.contains(cur) {
            return true;
        }
        match cur.find('.') {
            Some(idx) => cur = &cur[idx + 1..],
            None => return false,
        }
    }
}

/// Parse a hosts file (`0.0.0.0 host` / `127.0.0.1 host` lines). Replaces
/// the previous set atomically. Returns the number of entries loaded.
/// A missing/unreadable file installs an EMPTY set (allow-all bootstrap)
/// instead of failing: on a fresh install the VPN must come up first so
/// the hosts download itself can run.
pub fn load_blocklist(path: &str) -> usize {
    let text = match std::fs::read_to_string(path) {
        Ok(t) => t,
        Err(_) => {
            *blocklist().write().unwrap_or_else(|e| e.into_inner()) = HashSet::new();
            return 0;
        }
    };
    let mut set: HashSet<String> = HashSet::with_capacity(200_000);
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut parts = line.split_whitespace();
        match (parts.next(), parts.next()) {
            (Some(ip), Some(host)) if matches!(ip, "0.0.0.0" | "127.0.0.1" | "::") => {
                set.insert(host.trim_end_matches('.').to_ascii_lowercase());
            }
            _ => {}
        }
    }
    let count = set.len();
    *blocklist().write().unwrap_or_else(|e| e.into_inner()) = set;
    count
}

// ---------- DNS ----------

struct Query {
    qname: String,
    /// Offset just past qtype+qclass (end of the question section).
    question_end: usize,
}

fn parse_query(dns: &[u8]) -> Option<Query> {
    if dns.len() < 12 {
        return None;
    }
    if u16::from_be_bytes([dns[4], dns[5]]) == 0 {
        return None; // no questions
    }
    let mut pos = 12usize;
    let mut labels: Vec<&[u8]> = Vec::new();
    loop {
        if pos >= dns.len() {
            return None;
        }
        let len = dns[pos] as usize;
        if len == 0 {
            pos += 1;
            break;
        }
        if len & 0xC0 != 0 {
            return None; // compression pointers are invalid in a question
        }
        pos += 1;
        if pos + len > dns.len() {
            return None;
        }
        labels.push(&dns[pos..pos + len]);
        pos += len;
    }
    if pos + 4 > dns.len() {
        return None;
    }
    let qname = String::from_utf8_lossy(labels.join(b".".as_slice()).as_ref())
        .to_ascii_lowercase();
    Some(Query {
        qname,
        question_end: pos + 4,
    })
}

/// Build an NXDOMAIN answer reusing the original question verbatim.
fn build_nxdomain(query: &[u8], question_end: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(question_end);
    out.extend_from_slice(&query[..2]); // transaction id
    let rd = query[2] & 0x01;
    out.push(0x80 | rd); // QR=1, RD preserved
    out.push(0x03 | 0x80); // RA=1, RCODE=3 (NXDOMAIN)
    out.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    out.extend_from_slice(&0u16.to_be_bytes()); // ANCOUNT
    out.extend_from_slice(&0u16.to_be_bytes()); // NSCOUNT
    out.extend_from_slice(&0u16.to_be_bytes()); // ARCOUNT
    out.extend_from_slice(&query[12..question_end]);
    out
}

// ---------- IP / UDP ----------

#[derive(Clone, Copy)]
enum PacketAddr {
    V4([u8; 4]),
    V6([u8; 16]),
}

struct InPacket {
    addr: PacketAddr,
    src: [u8; 16],
    dst: [u8; 16],
    sport: u16,
    ip_id_flags: [u8; 4], // IPv4 id + flags/fragment offset, copied to reply
    dns: Vec<u8>,
}

fn parse_packet(buf: &[u8]) -> Option<InPacket> {
    if buf.is_empty() {
        return None;
    }
    match buf[0] >> 4 {
        4 => {
            if buf.len() < 20 {
                return None;
            }
            let ihl = (buf[0] & 0x0F) as usize * 4;
            if ihl < 20 || buf.len() < ihl + 8 || buf[9] != 17 {
                return None;
            }
            let total = u16::from_be_bytes([buf[2], buf[3]]) as usize;
            let end = total.min(buf.len()).max(ihl + 8);
            let udp = &buf[ihl..end];
            if udp.len() < 8 || u16::from_be_bytes([udp[2], udp[3]]) != 53 {
                return None;
            }
            let mut src = [0u8; 16];
            let mut dst = [0u8; 16];
            src[..4].copy_from_slice(&buf[12..16]);
            dst[..4].copy_from_slice(&buf[16..20]);
            Some(InPacket {
                addr: PacketAddr::V4([buf[16], buf[17], buf[18], buf[19]]),
                src,
                dst,
                sport: u16::from_be_bytes([udp[0], udp[1]]),
                ip_id_flags: [buf[4], buf[5], buf[6], buf[7]],
                dns: udp[8..].to_vec(),
            })
        }
        6 => {
            if buf.len() < 40 || buf[6] != 17 {
                return None;
            }
            let plen = u16::from_be_bytes([buf[4], buf[5]]) as usize;
            let end = (40 + plen).min(buf.len());
            let udp = &buf[40..end];
            if udp.len() < 8 || u16::from_be_bytes([udp[2], udp[3]]) != 53 {
                return None;
            }
            let mut src = [0u8; 16];
            let mut dst = [0u8; 16];
            src.copy_from_slice(&buf[8..24]);
            dst.copy_from_slice(&buf[24..40]);
            Some(InPacket {
                addr: PacketAddr::V6(dst),
                src,
                dst,
                sport: u16::from_be_bytes([udp[0], udp[1]]),
                ip_id_flags: [0; 4],
                dns: udp[8..].to_vec(),
            })
        }
        _ => None,
    }
}

fn checksum(data: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let mut chunks = data.chunks_exact(2);
    for c in &mut chunks {
        sum += u16::from_be_bytes([c[0], c[1]]) as u32;
    }
    if let Some(&b) = chunks.remainder().first() {
        sum += (b as u32) << 8;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    !(sum as u16)
}

fn build_packet(pkt: &InPacket, dns: &[u8]) -> Vec<u8> {
    match pkt.addr {
        PacketAddr::V4(_) => {
            let mut out = Vec::with_capacity(20 + 8 + dns.len());
            out.push(0x45);
            out.push(0);
            out.extend_from_slice(&((20 + 8 + dns.len()) as u16).to_be_bytes());
            out.extend_from_slice(&pkt.ip_id_flags[..2]);
            out.extend_from_slice(&pkt.ip_id_flags[2..]);
            out.push(64);
            out.push(17);
            out.extend_from_slice(&[0, 0]); // checksum placeholder
            out.extend_from_slice(&pkt.dst[..4]); // reply: swap src/dst
            out.extend_from_slice(&pkt.src[..4]);
            let csum = checksum(&out);
            out[10..12].copy_from_slice(&csum.to_be_bytes());
            out.extend_from_slice(&53u16.to_be_bytes());
            out.extend_from_slice(&pkt.sport.to_be_bytes());
            out.extend_from_slice(&((8 + dns.len()) as u16).to_be_bytes());
            out.extend_from_slice(&[0, 0]); // UDP checksum placeholder
            let udp_start = out.len() - 8;
            out.extend_from_slice(dns);
            // UDP checksum over pseudo-header.
            let mut pseudo = Vec::with_capacity(12 + out.len() - udp_start);
            pseudo.extend_from_slice(&pkt.dst[..4]);
            pseudo.extend_from_slice(&pkt.src[..4]);
            pseudo.push(0);
            pseudo.push(17);
            pseudo.extend_from_slice(&((8 + dns.len()) as u16).to_be_bytes());
            pseudo.extend_from_slice(&out[udp_start..]);
            let uc = checksum(&pseudo);
            out[udp_start + 6..udp_start + 8].copy_from_slice(&uc.to_be_bytes());
            out
        }
        PacketAddr::V6(_) => {
            let mut out = Vec::with_capacity(40 + 8 + dns.len());
            out.push(0x60);
            out.extend_from_slice(&[0, 0, 0]);
            out.extend_from_slice(&((8 + dns.len()) as u16).to_be_bytes());
            out.push(17);
            out.push(64);
            out.extend_from_slice(&pkt.dst); // swap
            out.extend_from_slice(&pkt.src);
            out.extend_from_slice(&53u16.to_be_bytes());
            out.extend_from_slice(&pkt.sport.to_be_bytes());
            out.extend_from_slice(&((8 + dns.len()) as u16).to_be_bytes());
            out.extend_from_slice(&[0, 0]);
            let udp_start = out.len() - 8;
            out.extend_from_slice(dns);
            let mut pseudo = Vec::with_capacity(40 + out.len() - udp_start);
            pseudo.extend_from_slice(&pkt.dst);
            pseudo.extend_from_slice(&pkt.src);
            pseudo.extend_from_slice(&((8 + dns.len()) as u32).to_be_bytes());
            pseudo.extend_from_slice(&[0, 0, 0, 17]);
            pseudo.extend_from_slice(&out[udp_start..]);
            let uc = checksum(&pseudo);
            out[udp_start + 6..udp_start + 8].copy_from_slice(&uc.to_be_bytes());
            out
        }
    }
}

fn write_tun(fd: jint, bytes: &[u8]) {
    let _guard = TUN_WRITE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let _ = unsafe { libc::write(fd as i32, bytes.as_ptr() as *const libc::c_void, bytes.len()) };
}

fn forward_query(fd: jint, pkt: InPacket, upstream: IpAddr) {
    let Ok(socket) = UdpSocket::bind("0.0.0.0:0") else {
        trace("dns: bind failed");
        return;
    };
    if !protect_socket(std::os::unix::io::AsRawFd::as_raw_fd(&socket)) {
        trace("dns: protect() failed");
    } else {
        trace("dns: protect() ok");
    }
    let _ = socket.set_read_timeout(Some(Duration::from_secs(5)));
    let dest = SocketAddr::new(upstream, 53);
    // Connected socket (mirrors the working DatagramSocket probe): the
    // unconnected send_to/recv form timed out in the field.
    if socket.connect(dest).is_err() {
        trace(&format!("dns: connect {upstream} failed"));
        return;
    }
    if socket.send(&pkt.dns).is_err() {
        trace(&format!("dns: send to {upstream} failed"));
        return;
    }
    let mut buf = [0u8; 65535];
    match socket.recv(&mut buf) {
        Ok(n) => {
            trace(&format!("dns: got reply from {upstream} n={n}"));
            write_tun(fd, &build_packet(&pkt, &buf[..n]));
        }
        Err(e) => trace(&format!("dns: recv from {upstream} failed: {e}")),
    }
}

// ---------- Generic IP forwarding ----------
// The builder adds a default route into the tun, so ALL traffic arrives
// here. DNS to an alias is filtered above; everything else is relayed
// over protected sockets (allowBypass in Kotlin) so the kernel routes it
// via the physical network. UDP is a socket cache; TCP is a userspace
// relay (raw sockets are unavailable: no CAP_NET_RAW).

/// Parse an IPv4 header. Returns (src, dst, protocol, payload_start, payload_end).
fn parse_ip(buf: &[u8]) -> Option<([u8; 4], [u8; 4], u8, usize, usize)> {
    if buf.len() < 20 || buf[0] >> 4 != 4 {
        return None;
    }
    let ihl = (buf[0] & 0x0F) as usize * 4;
    if ihl < 20 || buf.len() < ihl {
        return None;
    }
    let total = u16::from_be_bytes([buf[2], buf[3]]) as usize;
    let end = total.min(buf.len()).max(ihl);
    let mut src = [0u8; 4];
    let mut dst = [0u8; 4];
    src.copy_from_slice(&buf[12..16]);
    dst.copy_from_slice(&buf[16..20]);
    Some((src, dst, buf[9], ihl, end))
}

fn build_ipv4_packet(src: [u8; 4], dst: [u8; 4], proto: u8, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(20 + payload.len());
    out.push(0x45);
    out.push(0);
    out.extend_from_slice(&((20 + payload.len()) as u16).to_be_bytes());
    out.extend_from_slice(&NEXT_IP_ID.fetch_add(1, Ordering::Relaxed).to_be_bytes());
    out.extend_from_slice(&[0x40, 0]); // DF set
    out.push(64);
    out.push(proto);
    out.extend_from_slice(&[0, 0]);
    out.extend_from_slice(&src);
    out.extend_from_slice(&dst);
    let csum = checksum(&out);
    out[10..12].copy_from_slice(&csum.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

fn build_udp_packet(src: [u8; 4], dst: [u8; 4], sport: u16, dport: u16, payload: &[u8]) -> Vec<u8> {
    let mut udp = Vec::with_capacity(8 + payload.len());
    udp.extend_from_slice(&sport.to_be_bytes());
    udp.extend_from_slice(&dport.to_be_bytes());
    udp.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    udp.extend_from_slice(&[0, 0]);
    udp.extend_from_slice(payload);
    let mut pseudo = Vec::with_capacity(12 + udp.len());
    pseudo.extend_from_slice(&src);
    pseudo.extend_from_slice(&dst);
    pseudo.push(0);
    pseudo.push(17);
    pseudo.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    pseudo.extend_from_slice(&udp);
    let uc = checksum(&pseudo);
    udp[6..8].copy_from_slice(&uc.to_be_bytes());
    build_ipv4_packet(src, dst, 17, &udp)
}

const TCP_FIN: u8 = 0x01;
const TCP_SYN: u8 = 0x02;
const TCP_RST: u8 = 0x04;
const TCP_PSH: u8 = 0x08;
const TCP_ACK: u8 = 0x10;

fn build_tcp_packet(
    src: [u8; 4],
    dst: [u8; 4],
    sport: u16,
    dport: u16,
    seq: u32,
    ack: u32,
    flags: u8,
    window: u16,
    payload: &[u8],
) -> Vec<u8> {
    let mut tcp = Vec::with_capacity(20 + payload.len());
    tcp.extend_from_slice(&sport.to_be_bytes());
    tcp.extend_from_slice(&dport.to_be_bytes());
    tcp.extend_from_slice(&seq.to_be_bytes());
    tcp.extend_from_slice(&ack.to_be_bytes());
    tcp.push(0x50); // data offset 5
    tcp.push(flags);
    tcp.extend_from_slice(&window.to_be_bytes());
    tcp.extend_from_slice(&[0, 0]);
    tcp.extend_from_slice(&[0, 0]);
    tcp.extend_from_slice(payload);
    let mut pseudo = Vec::with_capacity(12 + tcp.len());
    pseudo.extend_from_slice(&src);
    pseudo.extend_from_slice(&dst);
    pseudo.push(0);
    pseudo.push(6);
    pseudo.extend_from_slice(&((20 + payload.len()) as u16).to_be_bytes());
    pseudo.extend_from_slice(&tcp);
    let tc = checksum(&pseudo);
    tcp[16..18].copy_from_slice(&tc.to_be_bytes());
    build_ipv4_packet(src, dst, 6, &tcp)
}

// ---------- UDP relay ----------

type UdpKey = ([u8; 4], u16, [u8; 4], u16); // client ip/port, server ip/port

fn udp_table() -> &'static Mutex<HashMap<UdpKey, Arc<UdpSocket>>> {
    static T: OnceLock<Mutex<HashMap<UdpKey, Arc<UdpSocket>>>> = OnceLock::new();
    T.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Map an alias destination IP to its real upstream (for the app-side
/// connect only; client-facing replies still use the alias). Non-alias
/// destinations pass through unchanged.
fn alias_upstream_v4(dst: [u8; 4], aliases: &[IpAddr], upstreams: &[IpAddr]) -> [u8; 4] {
    aliases
        .iter()
        .position(|a| matches!(a, IpAddr::V4(v) if v.octets() == dst))
        .and_then(|i| upstreams.get(i))
        .and_then(|u| if let IpAddr::V4(v) = u { Some(v.octets()) } else { None })
        .unwrap_or(dst)
}

fn handle_udp(fd: jint, src: [u8; 4], dst: [u8; 4], payload: &[u8], aliases: &[IpAddr], upstreams: &[IpAddr]) {
    if payload.len() < 8 {
        return;
    }
    let sport = u16::from_be_bytes([payload[0], payload[1]]);
    let dport = u16::from_be_bytes([payload[2], payload[3]]);
    let key: UdpKey = (src, sport, dst, dport);
    let socket = {
        let mut table = udp_table().lock().unwrap_or_else(|e| e.into_inner());
        if let Some(s) = table.get(&key) {
            s.clone()
        } else {
            trace(&format!("udp relay {src:?}:{sport} -> {dst:?}:{dport}"));
            let Ok(s) = UdpSocket::bind("0.0.0.0:0") else { return; };
            if !protect_socket(std::os::unix::io::AsRawFd::as_raw_fd(&s)) {
                trace("udp: protect() failed");
            } else {
                trace("udp: protect() ok");
            }
            let real_dst = alias_upstream_v4(dst, aliases, upstreams);
            if s.connect(SocketAddr::new(IpAddr::V4(real_dst.into()), dport)).is_err() {
                return;
            }
            // Keep idle NAT/TURN UDP mappings (e.g. Signal VoIP) alive for 2 minutes.
            let _ = s.set_read_timeout(Some(Duration::from_secs(120)));
            let arc = Arc::new(s);
            table.insert(key, arc.clone());
            // Reader thread for server -> client.
            let reader_key = key;
            let reader_arc = arc.clone();
            std::thread::spawn(move || udp_reader(fd, reader_key, reader_arc));
            arc
        }
    };
    let _ = socket.send(&payload[8..]);
}

fn udp_reader(fd: jint, key: UdpKey, socket: Arc<UdpSocket>) {
    let mut buf = [0u8; 65535];
    loop {
        match socket.recv(&mut buf) {
            Ok(n) => {
                let reply = build_udp_packet(key.2, key.0, key.3, key.1, &buf[..n]);
                write_tun(fd, &reply);
            }
            Err(_) => break, // timeout (60s idle) or socket error
        }
    }
    let mut table = udp_table().lock().unwrap_or_else(|e| e.into_inner());
    if table.get(&key).is_some_and(|s| Arc::ptr_eq(s, &socket)) {
        table.remove(&key);
    }
}

// ---------- TCP relay ----------

type TcpKey = ([u8; 4], u16, [u8; 4], u16); // client ip/port, server ip/port

#[derive(Clone, Copy, PartialEq)]
enum TcpState {
    SynReceived,
    Established,
    FinWait,
}

struct TcpConn {
    writer: TcpStream,
    server_isn: u32,
    client_seq: u32, // next seq expected from the client
    server_seq: u32, // next seq we will send to the client
    send_una: u32,   // oldest unacknowledged server seq
    client_wnd: u32, // client's advertised unscaled receive window
    unacked: VecDeque<(u32, Vec<u8>)>,
    dup_acks: u8,
    last_send: Instant,
    last_progress: Instant,
    state: TcpState,
    closed: bool,
}

impl TcpConn {
    /// Process an incoming ACK + receive window from the client.
    /// Returns `(progressed_or_opened, fast_retransmit_segment)`.
    fn on_ack(&mut self, ack: u32, window: u16, is_pure_ack: bool) -> (bool, Option<(u32, Vec<u8>)>) {
        let prev_wnd = self.client_wnd;
        self.client_wnd = window as u32;
        let mut wake = self.client_wnd > prev_wnd;
        let diff = ack.wrapping_sub(self.send_una) as i32;
        let max_diff = self.server_seq.wrapping_sub(self.send_una) as i32;
        if diff > 0 && diff <= max_diff {
            self.send_una = ack;
            self.dup_acks = 0;
            self.last_send = Instant::now();
            self.last_progress = Instant::now();
            wake = true;
            while let Some((seg_seq, seg_data)) = self.unacked.front() {
                let seg_end = seg_seq.wrapping_add(seg_data.len() as u32);
                if ack.wrapping_sub(seg_end) as i32 >= 0 {
                    self.unacked.pop_front();
                } else {
                    let trim = ack.wrapping_sub(*seg_seq) as i32;
                    if trim > 0 && (trim as usize) < seg_data.len() {
                        let (_, mut data) = self.unacked.pop_front().unwrap();
                        data.drain(0..trim as usize);
                        self.unacked.push_front((ack, data));
                    }
                    break;
                }
            }
            (wake, None)
        } else if diff == 0 && is_pure_ack && !self.unacked.is_empty() {
            self.dup_acks = self.dup_acks.saturating_add(1);
            if self.dup_acks >= 3 {
                self.dup_acks = 0;
                self.last_send = Instant::now();
                (wake, self.unacked.front().cloned())
            } else {
                (wake, None)
            }
        } else {
            if self.client_wnd > prev_wnd {
                self.last_progress = Instant::now();
            }
            (wake, None)
        }
    }

    fn in_flight(&self) -> usize {
        self.server_seq.wrapping_sub(self.send_una) as usize
    }
}

type TcpConnEntry = Arc<(Mutex<TcpConn>, Condvar)>;

const MAX_TCP_PAYLOAD: usize = 1460; // 1500 MTU - 20 IPv4 - 20 TCP
const TCP_RETX_TIMEOUT: Duration = Duration::from_millis(250);
const TCP_STALL_TIMEOUT: Duration = Duration::from_secs(30);
const TCP_DRAIN_TIMEOUT: Duration = Duration::from_secs(15);

fn tcp_table() -> &'static Mutex<HashMap<TcpKey, TcpConnEntry>> {
    static T: OnceLock<Mutex<HashMap<TcpKey, TcpConnEntry>>> = OnceLock::new();
    T.get_or_init(|| Mutex::new(HashMap::new()))
}

fn send_stream_data(fd: jint, key: TcpKey, entry: &TcpConnEntry, mut data: &[u8]) -> bool {
    let (lock, cvar) = &**entry;
    while !data.is_empty() {
        let action = {
            let mut c = lock.lock().unwrap_or_else(|e| e.into_inner());
            if c.closed {
                return false;
            }
            let wnd = c.client_wnd.min(65_535) as usize;
            let in_flight = c.in_flight();
            let avail = wnd.saturating_sub(in_flight);
            if avail > 0 {
                let send_len = data.len().min(avail).min(MAX_TCP_PAYLOAD);
                let slice = &data[..send_len];
                let seq = c.server_seq;
                let ack = c.client_seq;
                c.server_seq = c.server_seq.wrapping_add(send_len as u32);
                c.unacked.push_back((seq, slice.to_vec()));
                c.last_send = Instant::now();
                data = &data[send_len..];
                Some((seq, ack, slice.to_vec()))
            } else if c.last_progress.elapsed() >= TCP_STALL_TIMEOUT {
                c.closed = true;
                let _ = c.writer.shutdown(std::net::Shutdown::Both);
                return false;
            } else if !c.unacked.is_empty() && c.last_send.elapsed() >= TCP_RETX_TIMEOUT {
                c.last_send = Instant::now();
                let (rseq, rdata) = c.unacked.front().cloned().unwrap();
                Some((rseq, c.client_seq, rdata))
            } else {
                let (c, _) = cvar
                    .wait_timeout(c, Duration::from_millis(100))
                    .unwrap_or_else(|e| e.into_inner());
                if c.closed {
                    return false;
                }
                None
            }
        };
        if let Some((seq, ack, payload)) = action {
            let pkt = build_tcp_packet(key.2, key.0, key.3, key.1, seq, ack, TCP_PSH | TCP_ACK, 65535, &payload);
            write_tun(fd, &pkt);
        }
    }
    true
}

fn tcp_reader(fd: jint, key: TcpKey, mut reader: TcpStream, entry: TcpConnEntry) {
    let mut buf = [0u8; 16_384];
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break, // server closed
            Ok(n) => {
                if !send_stream_data(fd, key, &entry, &buf[..n]) {
                    break;
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    let (lock, cvar) = &*entry;
    // Drain unacknowledged bytes before sending FIN so the tail of a download is never lost.
    let drain_start = Instant::now();
    loop {
        let action = {
            let mut c = lock.lock().unwrap_or_else(|e| e.into_inner());
            if c.closed || c.unacked.is_empty() || drain_start.elapsed() >= TCP_DRAIN_TIMEOUT {
                break;
            }
            if c.last_send.elapsed() >= TCP_RETX_TIMEOUT {
                c.last_send = Instant::now();
                let (rseq, rdata) = c.unacked.front().cloned().unwrap();
                Some((rseq, c.client_seq, rdata))
            } else {
                let _ = cvar.wait_timeout(c, Duration::from_millis(100));
                None
            }
        };
        if let Some((seq, ack, payload)) = action {
            let pkt = build_tcp_packet(key.2, key.0, key.3, key.1, seq, ack, TCP_PSH | TCP_ACK, 65535, &payload);
            write_tun(fd, &pkt);
        }
    }
    // Server closed: send FIN to the client (unless RST already closed it), then drop the connection.
    let fin = {
        let mut c = lock.lock().unwrap_or_else(|e| e.into_inner());
        if c.closed {
            None
        } else {
            let seq = c.server_seq;
            c.server_seq = c.server_seq.wrapping_add(1);
            Some((seq, c.client_seq))
        }
    };
    if let Some((seq, ack)) = fin {
        let pkt = build_tcp_packet(key.2, key.0, key.3, key.1, seq, ack, TCP_FIN | TCP_ACK, 65535, &[]);
        write_tun(fd, &pkt);
    }
    let mut table = tcp_table().lock().unwrap_or_else(|e| e.into_inner());
    if table.get(&key).is_some_and(|c| Arc::ptr_eq(c, &entry)) {
        table.remove(&key);
    }
}

/// Connect a TCP socket to `addr` after protecting it, so the connect
/// itself never enters the tun (with a default route an unprotected
/// connect would loop straight back into the poll loop). Returns None
/// on failure/timeout.
fn connect_protected(addr: SocketAddr, timeout: Duration) -> Option<TcpStream> {
    use std::os::unix::io::FromRawFd;
    let SocketAddr::V4(v4) = addr else { return None; };
    unsafe {
        let fd = libc::socket(libc::AF_INET, libc::SOCK_STREAM, 0);
        if fd < 0 {
            trace(&format!("tcp: socket() failed: {}", std::io::Error::last_os_error()));
            return None;
        }
        if !protect_socket(fd) {
            trace("tcp: protect() failed (pre-connect)");
        } else {
            trace(&format!("tcp: protect() ok, connecting to {addr}"));
        }
        let flags = libc::fcntl(fd, libc::F_GETFL, 0);
        if flags >= 0 {
            libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
        let mut sa: libc::sockaddr_in = std::mem::zeroed();
        sa.sin_family = libc::AF_INET as libc::sa_family_t;
        sa.sin_port = v4.port().to_be();
        // octets() is already in network byte order; calling .to_be() here
        // byte-reverses every non-palindrome IPv4 address on little-endian.
        sa.sin_addr.s_addr = u32::from_ne_bytes(v4.ip().octets());
        let ret = libc::connect(
            fd,
            &sa as *const libc::sockaddr_in as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
        );
        if ret != 0 {
            let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if err != libc::EINPROGRESS {
                trace(&format!("tcp: connect({addr}) returned errno {err} ({})", std::io::Error::from_raw_os_error(err)));
                libc::close(fd);
                return None;
            }
            let mut pfd = libc::pollfd { fd, events: libc::POLLOUT, revents: 0 };
            let ready = libc::poll(&mut pfd, 1, timeout.as_millis() as libc::c_int);
            if ready <= 0 {
                trace(&format!("tcp: poll({addr}) ready={ready} errno={}", std::io::Error::last_os_error()));
                libc::close(fd);
                return None;
            }
            if pfd.revents & (libc::POLLOUT | libc::POLLERR | libc::POLLHUP) == 0 {
                trace(&format!("tcp: poll({addr}) revents={:#x} (no POLLOUT)", pfd.revents));
                libc::close(fd);
                return None;
            }
            let mut so_err: libc::c_int = 0;
            let mut len: libc::socklen_t = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
            let gr = libc::getsockopt(fd, libc::SOL_SOCKET, libc::SO_ERROR, &mut so_err as *mut _ as *mut libc::c_void, &mut len);
            if gr != 0 {
                trace(&format!("tcp: getsockopt(SO_ERROR) failed: {} for {addr}", std::io::Error::last_os_error()));
                libc::close(fd);
                return None;
            }
            if so_err != 0 {
                trace(&format!("tcp: SO_ERROR={so_err} ({}) for {addr}", std::io::Error::from_raw_os_error(so_err)));
                libc::close(fd);
                return None;
            }
        } else {
            trace(&format!("tcp: connect({addr}) completed immediately"));
        }
        // Restore blocking mode for the relay threads.
        let flags = libc::fcntl(fd, libc::F_GETFL, 0);
        if flags >= 0 {
            libc::fcntl(fd, libc::F_SETFL, flags & !libc::O_NONBLOCK);
        }
        Some(TcpStream::from_raw_fd(fd))
    }
}

/// SYN setup on its own thread: the blocking connect must not stall the
/// tun poll loop. `payload` is a copy of the TCP segment.
fn handle_tcp_syn(fd: jint, src: [u8; 4], dst: [u8; 4], payload: &[u8], aliases: &[IpAddr], upstreams: &[IpAddr]) {
    if payload.len() < 20 {
        return;
    }
    let sport = u16::from_be_bytes([payload[0], payload[1]]);
    let dport = u16::from_be_bytes([payload[2], payload[3]]);
    let seq = u32::from_be_bytes([payload[4], payload[5], payload[6], payload[7]]);
    let ack = u32::from_be_bytes([payload[8], payload[9], payload[10], payload[11]]);
    let key: TcpKey = (src, sport, dst, dport);
    let retransmit = {
        let table = tcp_table().lock().unwrap_or_else(|e| e.into_inner());
        table.get(&key).map(|entry| {
            // Retransmitted SYN: resend SYN-ACK with the original server ISN.
            let c = entry.0.lock().unwrap_or_else(|e| e.into_inner());
            (c.server_isn, c.client_seq)
        })
    };
    if let Some((server_isn, client_ack)) = retransmit {
        let pkt = build_tcp_packet(dst, src, dport, sport, server_isn, client_ack, TCP_SYN | TCP_ACK, 65535, &[]);
        write_tun(fd, &pkt);
        return;
    }
    // Connect to the real upstream when the destination is a DNS alias
    // (connecting to the alias would loop straight back into the tun).
    let real_dst = alias_upstream_v4(dst, aliases, upstreams);
    trace(&format!("tcp: SYN {src:?}:{sport} -> {dst:?}:{dport} (real {real_dst:?})"));
    let addr = SocketAddr::new(IpAddr::V4(real_dst.into()), dport);
    let Some(stream) = connect_protected(addr, Duration::from_secs(10)) else {
        trace(&format!("tcp: connect {addr} failed"));
        // Connection refused/unreachable: RST to the client.
        let pkt = build_tcp_packet(dst, src, dport, sport, ack, seq.wrapping_add(1), TCP_RST | TCP_ACK, 0, &[]);
        write_tun(fd, &pkt);
        return;
    };
    let _ = stream.set_nodelay(true);
    trace(&format!("tcp: connected {addr} (client {src:?}:{sport})"));
    let server_isn: u32 = (std::time::SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u32)
        .unwrap_or(0x1000))
        ^ ((src[0] as u32) << 24 | (sport as u32) << 8);
    let Ok(writer) = stream.try_clone() else { return; };
    let initial_wnd = u16::from_be_bytes([payload[14], payload[15]]) as u32;
    let now = Instant::now();
    let entry: TcpConnEntry = Arc::new((
        Mutex::new(TcpConn {
            writer,
            server_isn,
            client_seq: seq.wrapping_add(1),
            server_seq: server_isn.wrapping_add(1),
            send_una: server_isn.wrapping_add(1),
            client_wnd: if initial_wnd > 0 { initial_wnd } else { 65_535 },
            unacked: VecDeque::new(),
            dup_acks: 0,
            last_send: now,
            last_progress: now,
            state: TcpState::SynReceived,
            closed: false,
        }),
        Condvar::new(),
    ));
    {
        let mut table = tcp_table().lock().unwrap_or_else(|e| e.into_inner());
        table.insert(key, entry.clone());
    }
    // The reader thread owns the original stream for server -> client.
    std::thread::spawn(move || tcp_reader(fd, key, stream, entry));
    let pkt = build_tcp_packet(dst, src, dport, sport, server_isn, seq.wrapping_add(1), TCP_SYN | TCP_ACK, 65535, &[]);
    write_tun(fd, &pkt);
}

fn handle_tcp(fd: jint, src: [u8; 4], dst: [u8; 4], payload: &[u8], aliases: &[IpAddr], upstreams: &[IpAddr]) {
    if payload.len() < 20 {
        return;
    }
    let sport = u16::from_be_bytes([payload[0], payload[1]]);
    let dport = u16::from_be_bytes([payload[2], payload[3]]);
    let seq = u32::from_be_bytes([payload[4], payload[5], payload[6], payload[7]]);
    let ack = u32::from_be_bytes([payload[8], payload[9], payload[10], payload[11]]);
    let data_offset = ((payload[12] >> 4) as usize) * 4;
    let flags = payload[13];
    if data_offset < 20 || payload.len() < data_offset {
        return;
    }
    let window = u16::from_be_bytes([payload[14], payload[15]]);
    let data = &payload[data_offset..];
    let key: TcpKey = (src, sport, dst, dport);

    if flags & TCP_RST != 0 {
        let removed = tcp_table().lock().unwrap_or_else(|e| e.into_inner()).remove(&key);
        if let Some(entry) = removed {
            let mut c = entry.0.lock().unwrap_or_else(|e| e.into_inner());
            c.closed = true;
            let _ = c.writer.shutdown(std::net::Shutdown::Both);
            entry.1.notify_all();
        }
        return;
    }

    if flags & TCP_SYN != 0 && flags & TCP_ACK == 0 {
        // New connections are handled on a dedicated thread (see dispatch).
        return;
    }

    let Some(entry) = tcp_table().lock().unwrap_or_else(|e| e.into_inner()).get(&key).cloned() else {
        return; // no connection for this packet (e.g. stale)
    };
    let (ack_tuple, retx) = {
        let mut c = entry.0.lock().unwrap_or_else(|e| e.into_inner());
        if c.state == TcpState::SynReceived && flags & TCP_ACK != 0 && ack == c.server_seq {
            c.state = TcpState::Established;
        }
        let mut wake = false;
        let mut fast_retx = None;
        if flags & TCP_ACK != 0 {
            let is_pure_ack = data.is_empty() && flags & TCP_FIN == 0;
            let (w, r) = c.on_ack(ack, window, is_pure_ack);
            wake = w;
            fast_retx = r;
        }
        let mut need_ack = false;
        if !data.is_empty() {
            // Only forward in-order bytes; skip already-acked overlap and drop
            // future out-of-order segments so retransmits never corrupt the stream.
            let overlap = c.client_seq.wrapping_sub(seq) as i32;
            if overlap >= 0 && (overlap as usize) < data.len() {
                let new_data = &data[overlap as usize..];
                let _ = c.writer.write_all(new_data);
                c.client_seq = c.client_seq.wrapping_add(new_data.len() as u32);
            }
            need_ack = true;
        }
        if flags & TCP_FIN != 0 {
            if c.state != TcpState::FinWait && seq.wrapping_add(data.len() as u32) == c.client_seq {
                c.client_seq = c.client_seq.wrapping_add(1);
                let _ = c.writer.shutdown(std::net::Shutdown::Write);
                c.state = TcpState::FinWait;
                need_ack = true;
            } else if c.state == TcpState::FinWait {
                need_ack = true;
            }
        }
        let ack_pkt = if need_ack {
            Some((c.server_seq, c.client_seq))
        } else {
            None
        };
        let retx_pkt = fast_retx.map(|(rseq, rdata)| (rseq, c.client_seq, rdata));
        if wake {
            entry.1.notify_all();
        }
        (ack_pkt, retx_pkt)
    };
    if let Some((rseq, c_ack, rdata)) = retx {
        let pkt = build_tcp_packet(dst, src, dport, sport, rseq, c_ack, TCP_PSH | TCP_ACK, 65535, &rdata);
        write_tun(fd, &pkt);
    }
    if let Some((s_seq, c_ack)) = ack_tuple {
        let pkt = build_tcp_packet(dst, src, dport, sport, s_seq, c_ack, TCP_ACK, 65535, &[]);
        write_tun(fd, &pkt);
    }
}

fn handle_icmp_echo(fd: jint, src: [u8; 4], dst: [u8; 4], payload: &[u8]) {
    if payload.len() < 8 || payload[0] != 8 {
        return; // only echo requests
    }
    let mut reply = payload.to_vec();
    reply[0] = 0;
    reply[2..4].copy_from_slice(&[0, 0]);
    // ICMP checksum over the whole message.
    let csum = checksum(&reply);
    reply[2..4].copy_from_slice(&csum.to_be_bytes());
    write_tun(fd, &build_ipv4_packet(dst, src, 1, &reply));
}

/// Blocking tun loop. Returns when stopped or on a fatal fd error so the
/// Kotlin side can re-establish with backoff.
pub fn run_vpn(fd: jint, aliases: &[IpAddr], upstreams: &[IpAddr], heartbeat_path: Option<String>) {
    eprintln!("degoop-dns: run_vpn start fd={fd} aliases={aliases:?} upstreams={upstreams:?}");
    trace(&format!("run_vpn start fd={fd} aliases={aliases:?} upstreams={upstreams:?}"));
    STOPPED.store(false, Ordering::Relaxed);
    let mut buf = vec![0u8; 65535];
    let mut last_heartbeat = Instant::now();
    let write_heartbeat = |last_heartbeat: &mut Instant, heartbeat_path: &Option<String>| {
        if last_heartbeat.elapsed() >= Duration::from_secs(30) {
            *last_heartbeat = Instant::now();
            if let Some(path) = heartbeat_path {
                if let Ok(ms) = SystemTime::now().duration_since(UNIX_EPOCH) {
                    let _ = std::fs::write(path, ms.as_millis().to_string());
                }
            }
        }
    };
    while !STOPPED.load(Ordering::Relaxed) {
        let mut pfd = libc::pollfd {
            fd: fd as i32,
            events: libc::POLLIN,
            revents: 0,
        };
        let ready = unsafe { libc::poll(&mut pfd, 1, 1000) };
        if ready < 0 {
            // EINTR is harmless; any other poll error means the fd is dead.
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break;
        }
        if ready == 0 {
            // Idle: still heartbeat, otherwise a quiet VPN looks "stale".
            write_heartbeat(&mut last_heartbeat, &heartbeat_path);
            continue;
        }
        if pfd.revents & libc::POLLIN == 0 {
            continue;
        }
        let n = unsafe { libc::read(fd as i32, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
        if n <= 0 {
            // read error (or EOF): the tun interface is gone. Return so
            // Kotlin re-establishes instead of busy-looping on a dead fd.
            break;
        }
        write_heartbeat(&mut last_heartbeat, &heartbeat_path);
        let packet = &buf[..n as usize];
        let Some((src, dst, proto, start, end)) = parse_ip(packet) else {
            continue;
        };
        match proto {
            17 => {
                // UDP: DNS to an alias is filtered; non-alias UDP/53 and DoQ (UDP/853)
                // are dropped so apps cannot bypass the local blocklist.
                if end - start >= 8 {
                    let dport = u16::from_be_bytes([packet[start + 2], packet[start + 3]]);
                    if dport == 853 {
                        continue;
                    }
                    if dport == 53 {
                        if let Some(pkt) = parse_packet(packet) {
                            if let Some(query) = parse_query(&pkt.dns) {
                                if let Some(upstream) = alias_upstream(&pkt, aliases, upstreams) {
                                    if is_blocked(&query.qname) {
                                        trace(&format!("dns: BLOCKED {}", query.qname));
                                        let reply = build_nxdomain(&pkt.dns, query.question_end);
                                        write_tun(fd, &build_packet(&pkt, &reply));
                                    } else {
                                        trace(&format!("dns: forward {} -> {upstream}", query.qname));
                                        std::thread::spawn(move || forward_query(fd, pkt, upstream));
                                    }
                                }
                            }
                        }
                        continue;
                    }
                }
                handle_udp(fd, src, dst, &packet[start..end], aliases, upstreams);
            }
            6 => {
                // Reject DNS-over-TLS (TCP/853) and DNS-over-TCP (TCP/53) so Android's
                // Opportunistic Private DNS falls back to filtered UDP/53 instead of
                // tunneling all system DNS past the blocklist.
                let is_syn = end - start >= 14
                    && packet[start + 13] & TCP_SYN != 0
                    && packet[start + 13] & TCP_ACK == 0;
                if end - start >= 20 {
                    let dport = u16::from_be_bytes([packet[start + 2], packet[start + 3]]);
                    let allow_dot_now = dport == 853 && ALLOW_DOT.load(Ordering::Relaxed);
                    if (dport == 853 && !allow_dot_now) || dport == 53 {
                        if is_syn {
                            let sport = u16::from_be_bytes([packet[start], packet[start + 1]]);
                            let seq = u32::from_be_bytes([packet[start + 4], packet[start + 5], packet[start + 6], packet[start + 7]]);
                            let ack = u32::from_be_bytes([packet[start + 8], packet[start + 9], packet[start + 10], packet[start + 11]]);
                            let rst = build_tcp_packet(dst, src, dport, sport, ack, seq.wrapping_add(1), TCP_RST | TCP_ACK, 0, &[]);
                            write_tun(fd, &rst);
                            trace(&format!("dns: blocked TCP/{dport} -> {dst:?}"));
                        }
                        continue;
                    }
                }
                // SYN setup does a blocking connect: run it on a thread so
                // the poll loop (and DNS forwarding) is not stalled.
                if is_syn {
                    let payload = packet[start..end].to_vec();
                    let (a, u) = (aliases.to_vec(), upstreams.to_vec());
                    std::thread::spawn(move || handle_tcp_syn(fd, src, dst, &payload, &a, &u));
                } else {
                    handle_tcp(fd, src, dst, &packet[start..end], aliases, upstreams);
                }
            }
            1 => handle_icmp_echo(fd, src, dst, &packet[start..end]),
            _ => {}
        }
    }
}

fn alias_upstream(
    pkt: &InPacket,
    aliases: &[IpAddr],
    upstreams: &[IpAddr],
) -> Option<IpAddr> {
    aliases
        .iter()
        .position(|a| {
            matches!(
                (&pkt.addr, a),
                (PacketAddr::V4(b), IpAddr::V4(v)) if *b == v.octets()
            ) || matches!(
                (&pkt.addr, a),
                (PacketAddr::V6(b), IpAddr::V6(v)) if *b == v.octets()
            )
        })
        .and_then(|i| upstreams.get(i).copied())
}

// ---------- JNI ----------

fn jstring_to_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|v| v.to_string_lossy().into_owned())
        .unwrap_or_default()
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeLoadBlocklist(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jboolean {
    // Always succeed: a missing file means "empty blocklist" (bootstrap
    // mode), never a reason to keep the VPN down.
    let _ = load_blocklist(&jstring_to_string(&mut env, &path));
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeBlocklistCount(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    blocklist().read().map(|g| g.len() as jlong).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeIsBlocked(
    mut env: JNIEnv,
    _class: JClass,
    domain: JString,
) -> jboolean {
    if is_blocked(&jstring_to_string(&mut env, &domain)) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeGetTrace<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass,
) -> JString<'local> {
    let joined = {
        let mut out = String::new();
        if let Some(m) = TRACE_BUF.get() {
            if let Ok(buf) = m.lock() {
                out = buf.join("\n");
            }
        }
        out
    };
    env.new_string(joined).unwrap_or_else(|_| env.new_string("").unwrap())
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeUdpProbe<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass,
    server: JString,
) -> JString<'local> {
    let result = {
        let server = jstring_to_string(&mut env, &server);
        let query: [u8; 29] = [
            0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0, 7, b'e', b'x', b'a', b'm', b'p', b'l',
            b'e', 3, b'c', b'o', b'm', 0, 0, 1, 0, 1,
        ];
        match UdpSocket::bind("0.0.0.0:0") {
            Ok(socket) => {
                if !protect_socket(std::os::unix::io::AsRawFd::as_raw_fd(&socket)) {
                    "protect fail".to_string()
                } else {
                    let _ = socket.set_read_timeout(Some(Duration::from_secs(4)));
                    let dest: SocketAddr = match format!("{server}:53").parse() {
                        Ok(d) => d,
                        Err(e) => {
                            let _ = e;
                            // fall through with a sentinel that fails connect
                            SocketAddr::from(([127, 0, 0, 1], 9))
                        }
                    };
                    if socket.connect(dest).is_err() {
                        "connect fail".to_string()
                    } else if socket.send(&query).is_err() {
                        "send fail".to_string()
                    } else {
                        let mut buf = [0u8; 512];
                        match socket.recv(&mut buf) {
                            Ok(n) => format!("OK n={n}"),
                            Err(e) => format!("recv fail: {e}"),
                        }
                    }
                }
            }
            Err(e) => format!("bind fail: {e}"),
        }
    };
    env.new_string(result).unwrap_or_else(|_| env.new_string("").unwrap())
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    STOPPED.store(true, Ordering::Relaxed);
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeSetAllowDot(
    _env: JNIEnv,
    _class: JClass,
    allow: jboolean,
) {
    ALLOW_DOT.store(allow != JNI_FALSE, Ordering::Relaxed);
}

#[no_mangle]
pub extern "system" fn Java_com_local_dumbphonedpc_DnsRust_nativeRunVpn(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
    aliases_csv: JString,
    upstreams_csv: JString,
    heartbeat_path: JString,
    service: JObject,
) {
    if let Ok(vm) = env.get_java_vm() {
        let _ = JAVA_VM.set(vm);
    }
    // The service jobject arrives as a LOCAL reference, valid only for this
    // call. Store a GLOBAL ref instead: using the local one from worker
    // threads aborted the process ("use of invalid jobject").
    // Replace any global ref from a previous run (leaked intentionally:
    // jni 0.21.1 has no delete_global_ref on JNIEnv; one ref per restart).
    let _ = SERVICE_OBJ.swap(0, Ordering::Relaxed);
    if let Ok(global) = env.new_global_ref(service) {
        // Leak the GlobalRef wrapper: its Drop would delete the global ref
        // at function exit, leaving a stale handle. One per VPN start.
        let leaked: &'static jni::objects::GlobalRef = Box::leak(Box::new(global));
        SERVICE_OBJ.store(leaked.as_raw() as usize, Ordering::Relaxed);
    }
    // Lists arrive as comma-joined strings, NOT JObjectArrays: the
    // JObject::cast + &* pattern in the old string_array_to_vec took a
    // reference to the jobject *pointer variable* instead of the pointer,
    // which segfaulted the process on the first packet loop. Single
    // strings via jstring_to_string are safe.
    let parse_csv = |csv: &str| -> Vec<IpAddr> {
        csv.split(',').filter_map(|s| s.trim().parse().ok()).collect()
    };
    let aliases = parse_csv(&jstring_to_string(&mut env, &aliases_csv));
    let upstreams = parse_csv(&jstring_to_string(&mut env, &upstreams_csv));
    let hb = jstring_to_string(&mut env, &heartbeat_path);
    if !hb.is_empty() {
        let trace_path = hb.replace("dns_vpn_heartbeat", "dns-trace.log");
        let _ = TRACE_PATH.set(trace_path);
    }
    if aliases.is_empty() || upstreams.is_empty() {
        return;
    }
    run_vpn(fd, &aliases, &upstreams, if hb.is_empty() { None } else { Some(hb) });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_query(domain: &str, qtype: u16) -> Vec<u8> {
        let mut q = vec![0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
        for label in domain.split('.') {
            q.push(label.len() as u8);
            q.extend_from_slice(label.as_bytes());
        }
        q.push(0);
        q.extend_from_slice(&qtype.to_be_bytes());
        q.extend_from_slice(&1u16.to_be_bytes());
        q
    }

    #[test]
    fn parse_and_nxdomain() {
        let q = sample_query("example.com", 1);
        let parsed = parse_query(&q).unwrap();
        assert_eq!(parsed.qname, "example.com");
        assert_eq!(parsed.question_end, q.len());
        let r = build_nxdomain(&q, parsed.question_end);
        assert_eq!(&r[..2], &[0x12, 0x34]);
        assert_eq!(r[2] & 0x80, 0x80); // QR
        assert_eq!(r[3] & 0x0F, 3); // NXDOMAIN
        assert_eq!(&r[12..], &q[12..]); // question preserved
    }

    #[test]
    fn whitelist_wins_and_parent_walk_blocks() {
        let dir = std::env::temp_dir().join("degoop-test-hosts.txt");
        std::fs::write(
            &dir,
            "0.0.0.0 api.whatsapp.com\n0.0.0.0 blocked.example\n0.0.0.0 signal.org\n0.0.0.0 signal.group\n0.0.0.0 signal.me\n",
        )
        .unwrap();
        assert!(load_blocklist(dir.to_str().unwrap()) > 0);
        assert!(!is_blocked("api.whatsapp.com"));
        assert!(!is_blocked("chat.whatsapp.net"));
        for d in [
            "signal.org",
            "turn3.voip.signal.org",
            "sfu.voip.signal.org",
            "signal.art",
            "signal.group",
            "signal.link",
            "signal.me",
            "signal.tube",
        ] {
            assert!(!is_blocked(d), "{d} should be whitelisted");
        }
        assert!(is_blocked("blocked.example"));
        assert!(is_blocked("deep.sub.blocked.example"));
        assert!(!is_blocked("notblocked.example"));
    }

    #[test]
    fn ipv4_packet_roundtrip() {
        let query = sample_query("example.com", 1);
        let mut pkt = vec![0x45, 0];
        pkt.extend_from_slice(&((20 + 8 + query.len()) as u16).to_be_bytes());
        pkt.extend_from_slice(&[0, 1, 0, 0, 64, 17, 0, 0]);
        pkt.extend_from_slice(&[10, 0, 0, 5]);
        pkt.extend_from_slice(&[192, 0, 2, 2]);
        pkt.extend_from_slice(&1234u16.to_be_bytes());
        pkt.extend_from_slice(&53u16.to_be_bytes());
        pkt.extend_from_slice(&((8 + query.len()) as u16).to_be_bytes());
        pkt.extend_from_slice(&[0, 0]);
        pkt.extend_from_slice(&query);
        let parsed = parse_packet(&pkt).unwrap();
        let reply = build_packet(&parsed, b"\x12\x34\x81\x80\x00\x01");
        assert_eq!(&reply[12..16], &[192, 0, 2, 2]);
        assert_eq!(&reply[16..20], &[10, 0, 0, 5]);
        assert_eq!(u16::from_be_bytes([reply[20], reply[21]]), 53);
        assert_eq!(u16::from_be_bytes([reply[22], reply[23]]), 1234);
    }

    #[test]
    fn connect_protected_non_palindrome_ipv4() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let mut client = connect_protected(addr, Duration::from_secs(2))
            .expect("connect_protected should reach 127.0.0.1 without byte-reversing sin_addr");
        let (mut server, _) = listener.accept().unwrap();
        client.write_all(b"ping").unwrap();
        let mut buf = [0u8; 4];
        server.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"ping");
    }

    #[test]
    fn tcp_chunk_size_fits_tun_mtu() {
        assert!(20 + 20 + MAX_TCP_PAYLOAD <= 1500);
    }

    #[test]
    fn doh_domains_are_blocked() {
        assert!(is_blocked("dns.google"));
        assert!(is_blocked("chrome.cloudflare-dns.com"));
        assert!(is_blocked("use-application-dns.net"));
        assert!(!is_blocked("www.whatsapp.com"));
        assert!(!is_blocked("signal.org"));
    }

    #[test]
    fn extra_blocked_domains_match_exact_and_subdomains() {
        let allowed_in_report = [
            "freshmarketer.com",
            "claritybt.freshmarketer.com",
            "fwtracks.freshmarketer.com",
            "api.bugsnag.com",
            "app.bugsnag.com",
            "browser.sentry-cdn.com",
            "app.getsentry.com",
            "log.byteoversea.com",
            "udcm.yahoo.com",
            "log.fc.yahoo.com",
            "appmetrica.yandex.ru",
            "metrika.yandex.ru",
            "data.mistat.india.xiaomi.com",
            "data.mistat.rus.xiaomi.com",
            "metrics.data.hicloud.com",
            "metrics2.data.hicloud.com",
            "grs.hicloud.com",
            "logservice.hicloud.com",
            "logservice1.hicloud.com",
            "logbak.hicloud.com",
            "api-adservices.apple.com",
            "books-analytics-events.apple.com",
            "analytics-api.samsunghealthcn.com",
        ];
        for d in allowed_in_report {
            assert!(is_blocked(d), "{d} should be blocked");
        }
        assert!(!is_blocked("yahoo.com"));
        assert!(!is_blocked("apple.com"));
        assert!(!is_blocked("samsung.com"));
        assert!(!is_blocked("getsentry.com"));
    }

    #[test]
    fn tcp_ack_flow_control_and_fast_retransmit() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        let now = Instant::now();
        let mut conn = TcpConn {
            writer: stream,
            server_isn: 100,
            client_seq: 1,
            server_seq: 101 + 3000,
            send_una: 101,
            client_wnd: 4096,
            unacked: VecDeque::from([
                (101, vec![1u8; 1460]),
                (101 + 1460, vec![2u8; 1460]),
                (101 + 2920, vec![3u8; 80]),
            ]),
            dup_acks: 0,
            last_send: now,
            last_progress: now,
            state: TcpState::Established,
            closed: false,
        };
        assert_eq!(conn.in_flight(), 3000);

        // Partial ACK drains part of the first segment.
        let (wake, retx) = conn.on_ack(101 + 500, 2048, true);
        assert!(wake);
        assert!(retx.is_none());
        assert_eq!(conn.send_una, 601);
        assert_eq!(conn.in_flight(), 2500);
        assert_eq!(conn.unacked.front().unwrap().0, 601);
        assert_eq!(conn.unacked.front().unwrap().1.len(), 960);

        // Three dup ACKs trigger fast retransmit of the oldest unacked segment.
        assert!(conn.on_ack(601, 2048, true).1.is_none());
        assert!(conn.on_ack(601, 2048, true).1.is_none());
        let (_, retx) = conn.on_ack(601, 2048, true);
        assert_eq!(retx.unwrap().0, 601);

        // Full ACK empties the unacked queue.
        let (wake, retx) = conn.on_ack(101 + 3000, 65535, true);
        assert!(wake);
        assert!(retx.is_none());
        assert!(conn.unacked.is_empty());
        assert_eq!(conn.in_flight(), 0);
    }
}
