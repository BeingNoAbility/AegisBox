//! WSL2-style automatic localhost TCP port mirror for Transparent Desktop hosts.
//!
//! Security & Reliability Invariants:
//! 1. **Strict AnyIP Filter**: mirrors ONLY `TCP_LISTEN (0A)` sockets bound to `0.0.0.0`,
//!    `127.0.0.1`, `::`, `::1`, or `::ffff:127.0.0.1` with `port >= 1024` (rejecting arbitrary
//!    AnyIP binds like `8.8.8.8` / `10.88.0.2` / `127.0.53.1`, port `:53`, internal TPROXY ports,
//!    and explicitly published ports in `excluded_mirror_ports`).
//! 2. **Zero LAN Exposure**: host listeners ALWAYS bind `127.0.0.1:<port>` ONLY.
//! 3. **Bounded & Non-Crashing**: cap `64` ports, bind conflicts recorded as `conflict: true`,
//!    vanished listeners torn down after 2 consecutive missing polls (~3s), paused while frozen.

use aegis_proto::MirroredPortEntry;
use std::collections::{BTreeMap, HashSet};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::mem::{size_of, MaybeUninit};
use std::net::{Shutdown, TcpListener, TcpStream};
use std::os::unix::io::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::sys::{lock_or_recover, setns};
use crate::unix_util::{drain_pipe, WakePipe};

pub(crate) const MAX_MIRRORED_PORTS: usize = 64;
const MIRROR_POLL_INTERVAL_MS: libc::c_int = 1500;
const MISSING_POLLS_THRESHOLD: u8 = 2;
const MAX_CONNS_PER_MIRROR_PORT: usize = 64;
const MIRROR_CONNECT_TIMEOUT: Duration = Duration::from_secs(3);
const MIRROR_IDLE_TIMEOUT: Duration = Duration::from_secs(120);

const V6_UNSPEC: [u8; 16] = [0; 16];
const V6_LOOPBACK: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
const V6_MAPPED_LOOPBACK: [u8; 16] = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 127, 0, 0, 1];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct DiscoveredPort {
    pub has_v4: bool,
    pub has_v6: bool,
}

/// Parse `/proc/<pid>/net/tcp` (or `tcp6`) applying the strict AnyIP security filter:
/// ONLY `TCP_LISTEN (0A)` on `0.0.0.0`, `127.0.0.1`, `::`, `::1`, or `::ffff:127.0.0.1`
/// with `port >= 1024` (and `!= 53`).
pub(crate) fn parse_proc_net_tcp_lines(content: &str, is_v6: bool) -> Vec<u16> {
    let mut ports = Vec::new();
    for line in content.lines().skip(1) {
        let mut cols = line.split_whitespace();
        let _sl = cols.next();
        let Some(local_addr) = cols.next() else { continue };
        let _rem = cols.next();
        let Some(state) = cols.next() else { continue };
        if !state.eq_ignore_ascii_case("0A") {
            continue;
        }
        let Some((ip_hex, port_hex)) = local_addr.split_once(':') else { continue };
        let Ok(port) = u16::from_str_radix(port_hex, 16) else { continue };
        if port < 1024 || port == 53 {
            continue;
        }
        let allowed = if is_v6 {
            parse_proc_ipv6_allowed(ip_hex)
        } else {
            parse_proc_ipv4_allowed(ip_hex)
        };
        if allowed && !ports.contains(&port) {
            ports.push(port);
        }
    }
    ports
}

fn parse_proc_ipv4_allowed(hex: &str) -> bool {
    if hex.len() != 8 {
        return false;
    }
    let Ok(word) = u32::from_str_radix(hex, 16) else { return false };
    let octets = word.to_ne_bytes();
    octets == [0, 0, 0, 0] || octets == [127, 0, 0, 1]
}

fn parse_proc_ipv6_allowed(hex: &str) -> bool {
    if hex.len() != 32 {
        return false;
    }
    let mut ip = [0u8; 16];
    for idx in 0..4 {
        let Ok(word) = u32::from_str_radix(&hex[idx * 8..idx * 8 + 8], 16) else {
            return false;
        };
        ip[idx * 4..idx * 4 + 4].copy_from_slice(&word.to_ne_bytes());
    }
    ip == V6_UNSPEC || ip == V6_LOOPBACK || ip == V6_MAPPED_LOOPBACK
}

/// Merge IPv4 and IPv6 `/proc/net/tcp*` scans, excluding `internal_ports` and `excluded_ports`,
/// capped deterministically at `MAX_MIRRORED_PORTS` (64).
pub(crate) fn merge_discovered_ports(
    tcp4_content: &str,
    tcp6_content: &str,
    internal_ports: &HashSet<u16>,
    excluded_ports: &HashSet<u16>,
) -> BTreeMap<u16, DiscoveredPort> {
    let mut map: BTreeMap<u16, DiscoveredPort> = BTreeMap::new();
    for p in parse_proc_net_tcp_lines(tcp4_content, false) {
        if !internal_ports.contains(&p) && !excluded_ports.contains(&p) {
            map.entry(p)
                .and_modify(|d| d.has_v4 = true)
                .or_insert(DiscoveredPort { has_v4: true, has_v6: false });
        }
    }
    for p in parse_proc_net_tcp_lines(tcp6_content, true) {
        if !internal_ports.contains(&p) && !excluded_ports.contains(&p) {
            map.entry(p)
                .and_modify(|d| d.has_v6 = true)
                .or_insert(DiscoveredPort { has_v4: false, has_v6: true });
        }
    }
    while map.len() > MAX_MIRRORED_PORTS {
        if let Some((&last_k, _)) = map.iter().next_back() {
            map.remove(&last_k);
        } else {
            break;
        }
    }
    map
}

enum MirrorDialCmd {
    Connect {
        port: u16,
        use_v6: bool,
        reply: mpsc::SyncSender<Result<TcpStream, String>>,
    },
    Shutdown,
}

struct ActiveListener {
    stop: Arc<AtomicBool>,
    wake_wr: Option<File>,
    thread: Option<JoinHandle<()>>,
    target: Arc<Mutex<DiscoveredPort>>,
}

impl ActiveListener {
    fn stop_and_join(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        WakePipe::signal_and_close(&mut self.wake_wr);
        if let Some(h) = self.thread.take() {
            let _ = h.join();
        }
    }
}

enum MirrorSlot {
    Active { listener: ActiveListener, missing_polls: u8 },
    Conflict { target: DiscoveredPort, missing_polls: u8 },
}

pub(crate) struct PortMirror {
    stop: Arc<AtomicBool>,
    wake_wr: Mutex<Option<File>>,
    sync_wake_wr: Mutex<Option<File>>,
    sync_waiters: Arc<Mutex<Vec<mpsc::SyncSender<()>>>>,
    dial_tx: Mutex<Option<mpsc::Sender<MirrorDialCmd>>>,
    snapshot: Arc<Mutex<Vec<MirroredPortEntry>>>,
    threads: Mutex<Vec<JoinHandle<()>>>,
}

impl PortMirror {
    pub(crate) fn start(
        inst_id: u32,
        leader_pid: i32,
        netns_fd: OwnedFd,
        internal_ports: HashSet<u16>,
        excluded_ports: Arc<Mutex<HashSet<u16>>>,
        engine_stop: Arc<AtomicBool>,
        frozen: Arc<AtomicBool>,
    ) -> Result<Self, String> {
        let (wake_rd, wake_wr) = WakePipe::new()?.into_parts();
        let (sync_wake_rd, sync_wake_wr) = WakePipe::new()?.into_parts();
        let sync_waiters: Arc<Mutex<Vec<mpsc::SyncSender<()>>>> = Arc::new(Mutex::new(Vec::new()));
        let (dial_tx, dial_rx) = mpsc::channel::<MirrorDialCmd>();
        let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<(), String>>(1);

        let dial_stop = Arc::clone(&engine_stop);
        let dial_handle = thread::Builder::new()
            .name(format!("tproxy-mdial-{inst_id}"))
            .spawn(move || {
                let ns_res = setns(netns_fd.as_fd(), libc::CLONE_NEWNET);
                drop(netns_fd);
                if let Err(err) = ns_res {
                    let _ = ready_tx.send(Err(format!("mirror setns failed: {err}")));
                    return;
                }
                let _ = ready_tx.send(Ok(()));
                while let Ok(cmd) = dial_rx.recv() {
                    match cmd {
                        MirrorDialCmd::Connect { port, use_v6, reply } => {
                            if dial_stop.load(Ordering::Relaxed) {
                                let _ = reply.send(Err("mirror stopping".into()));
                                break;
                            }
                            let _ = reply.send(initiate_nonblocking_local_connect(port, use_v6));
                        }
                        MirrorDialCmd::Shutdown => break,
                    }
                }
            })
            .map_err(|e| format!("spawn tproxy-mdial failed: {e}"))?;

        ready_rx
            .recv()
            .map_err(|_| "mirror dial thread terminated during setup".to_string())??;

        let snapshot = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let (scan_stop, scan_eng_stop, scan_snap, scan_dial_tx, scan_waiters) = (
            Arc::clone(&stop),
            Arc::clone(&engine_stop),
            Arc::clone(&snapshot),
            dial_tx.clone(),
            Arc::clone(&sync_waiters),
        );
        let scan_handle = thread::Builder::new()
            .name(format!("tproxy-mir-{inst_id}"))
            .spawn(move || {
                scanner_loop(
                    leader_pid,
                    internal_ports,
                    excluded_ports,
                    scan_dial_tx,
                    scan_snap,
                    wake_rd,
                    sync_wake_rd,
                    scan_waiters,
                    scan_stop,
                    scan_eng_stop,
                    frozen,
                );
            })
            .map_err(|e| format!("spawn tproxy-mir scanner failed: {e}"))?;

        Ok(Self {
            stop,
            wake_wr: Mutex::new(Some(wake_wr)),
            sync_wake_wr: Mutex::new(Some(sync_wake_wr)),
            sync_waiters,
            dial_tx: Mutex::new(Some(dial_tx)),
            snapshot,
            threads: Mutex::new(vec![scan_handle, dial_handle]),
        })
    }

    pub(crate) fn snapshot(&self) -> Vec<MirroredPortEntry> {
        lock_or_recover(&self.snapshot).clone()
    }

    /// Synchronously wakes `scanner_loop` so any listener colliding with `excluded_ports`
    /// is torn down and joined BEFORE explicit host port publishing calls `bind()`.
    pub(crate) fn sync_excluded_now(&self) {
        if self.stop.load(Ordering::Relaxed) {
            return;
        }
        let (tx, rx) = mpsc::sync_channel::<()>(1);
        lock_or_recover(&self.sync_waiters).push(tx);
        if let Some(ref mut f) = *lock_or_recover(&self.sync_wake_wr) {
            let _ = f.write_all(b"S");
        } else {
            return;
        }
        let _ = rx.recv_timeout(Duration::from_secs(3));
    }

    pub(crate) fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        WakePipe::signal_and_close(&mut lock_or_recover(&self.wake_wr));
        WakePipe::signal_and_close(&mut lock_or_recover(&self.sync_wake_wr));
        if let Some(tx) = lock_or_recover(&self.dial_tx).take() {
            let _ = tx.send(MirrorDialCmd::Shutdown);
        }
        for h in lock_or_recover(&self.threads).drain(..) {
            let _ = h.join();
        }
    }
}

impl Drop for PortMirror {
    fn drop(&mut self) {
        self.stop();
    }
}

#[allow(clippy::too_many_arguments)]
fn scanner_loop(
    leader_pid: i32,
    internal_ports: HashSet<u16>,
    excluded_ports: Arc<Mutex<HashSet<u16>>>,
    dial_tx: mpsc::Sender<MirrorDialCmd>,
    snapshot: Arc<Mutex<Vec<MirroredPortEntry>>>,
    wake_rd: File,
    sync_wake_rd: File,
    sync_waiters: Arc<Mutex<Vec<mpsc::SyncSender<()>>>>,
    stop: Arc<AtomicBool>,
    engine_stop: Arc<AtomicBool>,
    frozen: Arc<AtomicBool>,
) {
    let mut slots: BTreeMap<u16, MirrorSlot> = BTreeMap::new();
    let tcp4_path = format!("/proc/{leader_pid}/net/tcp");
    let tcp6_path = format!("/proc/{leader_pid}/net/tcp6");

    while !stop.load(Ordering::Relaxed) && !engine_stop.load(Ordering::Relaxed) {
        let excluded_copy = lock_or_recover(&excluded_ports).clone();
        // Always release any port newly claimed by explicit publish (even while frozen) and ACK sync waiters.
        let excluded_active: Vec<u16> =
            slots.keys().copied().filter(|p| excluded_copy.contains(p)).collect();
        let removed_any = !excluded_active.is_empty();
        for p in excluded_active {
            if let Some(MirrorSlot::Active { mut listener, .. }) = slots.remove(&p) {
                listener.stop_and_join();
            }
        }
        if removed_any {
            *lock_or_recover(&snapshot) = slots
                .iter()
                .map(|(&port, s)| MirroredPortEntry {
                    port,
                    conflict: matches!(s, MirrorSlot::Conflict { .. }),
                })
                .collect();
        }
        for tx in lock_or_recover(&sync_waiters).drain(..) {
            let _ = tx.send(());
        }

        if !frozen.load(Ordering::Relaxed) {
            let tcp4 = fs::read_to_string(&tcp4_path).unwrap_or_default();
            let tcp6 = fs::read_to_string(&tcp6_path).unwrap_or_default();
            let discovered = merge_discovered_ports(&tcp4, &tcp6, &internal_ports, &excluded_copy);

            let mut to_remove = Vec::new();
            let mut to_retry = Vec::new();
            for (&port, slot) in slots.iter_mut() {
                if let Some(&disc) = discovered.get(&port) {
                    match slot {
                        MirrorSlot::Active { listener, missing_polls } => {
                            *missing_polls = 0;
                            *lock_or_recover(&listener.target) = disc;
                        }
                        MirrorSlot::Conflict { target, missing_polls } => {
                            *missing_polls = 0;
                            *target = disc;
                            to_retry.push((port, disc));
                        }
                    }
                } else {
                    let mp = match slot {
                        MirrorSlot::Active { missing_polls, .. }
                        | MirrorSlot::Conflict { missing_polls, .. } => {
                            *missing_polls = missing_polls.saturating_add(1);
                            *missing_polls
                        }
                    };
                    if mp >= MISSING_POLLS_THRESHOLD {
                        to_remove.push(port);
                    }
                }
            }
            for port in to_remove {
                if let Some(MirrorSlot::Active { mut listener, .. }) = slots.remove(&port) {
                    listener.stop_and_join();
                }
            }
            for (port, disc) in to_retry {
                if let Ok(listener) = spawn_host_mirror_listener(port, disc, dial_tx.clone()) {
                    slots.insert(port, MirrorSlot::Active { listener, missing_polls: 0 });
                }
            }
            for (port, disc) in discovered {
                if slots.contains_key(&port) || slots.len() >= MAX_MIRRORED_PORTS {
                    continue;
                }
                let entry = match spawn_host_mirror_listener(port, disc, dial_tx.clone()) {
                    Ok(listener) => MirrorSlot::Active { listener, missing_polls: 0 },
                    Err(_) => MirrorSlot::Conflict { target: disc, missing_polls: 0 },
                };
                slots.insert(port, entry);
            }

            *lock_or_recover(&snapshot) = slots
                .iter()
                .map(|(&port, s)| MirroredPortEntry {
                    port,
                    conflict: matches!(s, MirrorSlot::Conflict { .. }),
                })
                .collect();
        }

        let mut pfds = [
            libc::pollfd { fd: wake_rd.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: sync_wake_rd.as_raw_fd(), events: libc::POLLIN, revents: 0 },
        ];
        // SAFETY: `pfds` holds 2 initialized `pollfd` entries referencing live wake pipes.
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, MIRROR_POLL_INTERVAL_MS) };
        if rc > 0 {
            if (pfds[0].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                break;
            }
            if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                drain_pipe(sync_wake_rd.as_raw_fd());
            }
        }
    }

    for (_, slot) in slots {
        if let MirrorSlot::Active { mut listener, .. } = slot {
            listener.stop_and_join();
        }
    }
    lock_or_recover(&snapshot).clear();
    for tx in lock_or_recover(&sync_waiters).drain(..) {
        let _ = tx.send(());
    }
}

fn spawn_host_mirror_listener(
    port: u16,
    initial_target: DiscoveredPort,
    dial_tx: mpsc::Sender<MirrorDialCmd>,
) -> Result<ActiveListener, String> {
    // STRICT SECURITY INVARIANT: bind 127.0.0.1 ONLY (zero LAN exposure!).
    let listener = TcpListener::bind(("127.0.0.1", port))
        .map_err(|e| format!("mirror bind 127.0.0.1:{port} failed: {e}"))?;
    let _ = listener.set_nonblocking(true);
    let (wake_rd, wake_wr) = WakePipe::new()?.into_parts();
    let stop = Arc::new(AtomicBool::new(false));
    let target = Arc::new(Mutex::new(initial_target));
    let (stop_c, target_c) = (Arc::clone(&stop), Arc::clone(&target));
    let handle = thread::Builder::new()
        .name(format!("tproxy-ml-{port}"))
        .spawn(move || serve_mirror_listener(listener, port, target_c, dial_tx, wake_rd, stop_c))
        .map_err(|e| format!("spawn mirror listener {port} failed: {e}"))?;
    Ok(ActiveListener { stop, wake_wr: Some(wake_wr), thread: Some(handle), target })
}

struct MirrorConnGuard(Arc<AtomicUsize>);
impl Drop for MirrorConnGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn try_acquire_mirror_conn(counter: &Arc<AtomicUsize>) -> Option<MirrorConnGuard> {
    let mut cur = counter.load(Ordering::Acquire);
    loop {
        if cur >= MAX_CONNS_PER_MIRROR_PORT {
            return None;
        }
        match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Acquire) {
            Ok(_) => return Some(MirrorConnGuard(Arc::clone(counter))),
            Err(v) => cur = v,
        }
    }
}

fn serve_mirror_listener(
    listener: TcpListener,
    port: u16,
    target: Arc<Mutex<DiscoveredPort>>,
    dial_tx: mpsc::Sender<MirrorDialCmd>,
    wake_rd: File,
    stop: Arc<AtomicBool>,
) {
    let inflight = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Relaxed) {
        let mut pfds = [
            libc::pollfd { fd: listener.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: wake_rd.as_raw_fd(), events: libc::POLLIN, revents: 0 },
        ];
        // SAFETY: `pfds` holds 2 initialized `pollfd` entries referencing live descriptors.
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, -1) };
        if stop.load(Ordering::Relaxed) || rc <= 0 {
            continue;
        }
        if (pfds[1].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            break;
        }
        if (pfds[0].revents & libc::POLLIN) == 0 {
            continue;
        }
        while let Ok((client, _)) = listener.accept() {
            let Some(guard) = try_acquire_mirror_conn(&inflight) else {
                drop(client);
                break;
            };
            let disc = *lock_or_recover(&target);
            let (tx, st) = (dial_tx.clone(), Arc::clone(&stop));
            let _ = thread::Builder::new().name(format!("tproxy-mf-{port}")).spawn(move || {
                let _g = guard;
                let _ = client.set_nonblocking(false);
                if let Ok(ct_stream) = dial_container_target(&tx, port, disc) {
                    pump_tcp_pair(client, ct_stream, st);
                }
            });
        }
    }
}

fn dial_container_target(
    dial_tx: &mpsc::Sender<MirrorDialCmd>,
    port: u16,
    disc: DiscoveredPort,
) -> Result<TcpStream, String> {
    let prefer_v6 = !disc.has_v4 && disc.has_v6;
    match dial_once(dial_tx, port, prefer_v6) {
        Ok(s) => Ok(s),
        Err(first) if !prefer_v6 && disc.has_v6 => dial_once(dial_tx, port, true).or(Err(first)),
        Err(e) => Err(e),
    }
}

fn dial_once(dial_tx: &mpsc::Sender<MirrorDialCmd>, port: u16, use_v6: bool) -> Result<TcpStream, String> {
    let (rtx, rrx) = mpsc::sync_channel(1);
    dial_tx
        .send(MirrorDialCmd::Connect { port, use_v6, reply: rtx })
        .map_err(|_| "mirror dial worker closed".to_string())?;
    let sock = rrx
        .recv_timeout(Duration::from_secs(2))
        .map_err(|_| "mirror dial init timeout".to_string())??;
    finish_nonblocking_connect(sock, MIRROR_CONNECT_TIMEOUT)
}

fn initiate_nonblocking_local_connect(port: u16, use_v6: bool) -> Result<TcpStream, String> {
    let family = if use_v6 { libc::AF_INET6 } else { libc::AF_INET };
    // SAFETY: `socket` takes scalar constants only.
    let raw = unsafe {
        libc::socket(family, libc::SOCK_STREAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0)
    };
    if raw < 0 {
        return Err(format!("mirror socket() failed: {}", std::io::Error::last_os_error()));
    }
    // SAFETY: `raw >= 0` is a newly created exclusively owned socket FD.
    let fd = unsafe { OwnedFd::from_raw_fd(raw) };
    let rc = if use_v6 {
        // SAFETY: `sockaddr_in6` is a C POD struct where all-zeroes is valid.
        let mut sa: libc::sockaddr_in6 = unsafe { MaybeUninit::zeroed().assume_init() };
        sa.sin6_family = libc::AF_INET6 as _;
        sa.sin6_port = port.to_be();
        sa.sin6_addr.s6_addr = V6_LOOPBACK;
        // SAFETY: `fd` is valid and `sa` has exact size `size_of::<sockaddr_in6>()`.
        unsafe {
            libc::connect(
                fd.as_raw_fd(),
                (&sa as *const libc::sockaddr_in6).cast::<libc::sockaddr>(),
                size_of::<libc::sockaddr_in6>() as libc::socklen_t,
            )
        }
    } else {
        // SAFETY: `sockaddr_in` is a C POD struct where all-zeroes is valid.
        let mut sa: libc::sockaddr_in = unsafe { MaybeUninit::zeroed().assume_init() };
        sa.sin_family = libc::AF_INET as _;
        sa.sin_port = port.to_be();
        sa.sin_addr.s_addr = u32::from_ne_bytes([127, 0, 0, 1]);
        // SAFETY: `fd` is valid and `sa` has exact size `size_of::<sockaddr_in>()`.
        unsafe {
            libc::connect(
                fd.as_raw_fd(),
                (&sa as *const libc::sockaddr_in).cast::<libc::sockaddr>(),
                size_of::<libc::sockaddr_in>() as libc::socklen_t,
            )
        }
    };
    if rc != 0 && std::io::Error::last_os_error().raw_os_error() != Some(libc::EINPROGRESS) {
        return Err(format!("mirror connect(:{port}) failed"));
    }
    Ok(TcpStream::from(fd))
}

fn finish_nonblocking_connect(stream: TcpStream, timeout: Duration) -> Result<TcpStream, String> {
    let fd = stream.as_raw_fd();
    let deadline = Instant::now() + timeout;
    loop {
        let rem = deadline.saturating_duration_since(Instant::now());
        if rem.is_zero() {
            return Err("mirror TCP connect timed out".into());
        }
        let mut pfd = libc::pollfd { fd, events: libc::POLLOUT, revents: 0 };
        // SAFETY: `pfd` is a valid stack `pollfd` referencing live `stream`.
        let rc = unsafe { libc::poll(&mut pfd, 1, rem.as_millis().min(i32::MAX as u128) as _) };
        if rc < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err("mirror poll failed".into());
        }
        if rc == 0 {
            return Err("mirror TCP connect timed out".into());
        }
        if super::sock_util::socket_so_error(fd) != 0 {
            return Err("mirror TCP connect refused".into());
        }
        let _ = stream.set_nonblocking(false);
        return Ok(stream);
    }
}

fn relay_one_way(mut src: TcpStream, mut dst: TcpStream, stop: Arc<AtomicBool>) {
    let mut buf = [0u8; 16384];
    let mut last_io = Instant::now();
    while !stop.load(Ordering::Relaxed) {
        match src.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                last_io = Instant::now();
                if dst.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                if last_io.elapsed() >= MIRROR_IDLE_TIMEOUT {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    let _ = dst.shutdown(Shutdown::Write);
}

fn pump_tcp_pair(a: TcpStream, b: TcpStream, stop: Arc<AtomicBool>) {
    let _ = a.set_nodelay(true);
    let _ = b.set_nodelay(true);
    let _ = a.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = b.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = a.set_write_timeout(Some(Duration::from_secs(15)));
    let _ = b.set_write_timeout(Some(Duration::from_secs(15)));
    let (Ok(a_r), Ok(b_w)) = (a.try_clone(), b.try_clone()) else { return };
    let st_sub = Arc::clone(&stop);
    let t = thread::spawn(move || relay_one_way(a_r, b_w, st_sub));
    relay_one_way(b, a, stop);
    let _ = t.join();
}
