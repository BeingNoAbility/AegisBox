//! Persistent 4-connection App FD Broker client (`net_relay.sock` v2, `SCM_RIGHTS`).
//!
//! All 4 worker threads live strictly inside Android's Host NetNS so they can:
//! 1. Connect inward to the unprivileged App's `0700` `AF_UNIX` socket, verify
//!    `SO_PEERCRED == expected_app_uid`, and perform the 64-byte mutual constant-time token
//!    handshake ONCE per persistent connection.
//! 2. Refresh `HostNicCache` safely in Host NetNS.
//! 3. Send fixed 24-byte mint requests and receive 5-byte `[status(1) | net_gen(4 BE)]` replies
//!    plus optional 1 `SCM_RIGHTS` FD (`MSG_CMSG_CLOEXEC`, wrapped immediately in `OwnedFd`),
//!    auto-reconnecting once on EOF/EPIPE so App restarts are seamless.

use aegis_proto::{
    NET_RELAY_AF_INET, NET_RELAY_AF_INET6, NET_RELAY_OP_MINT_TCP, NET_RELAY_OP_MINT_UDP_EIM,
    NET_RELAY_STATUS_CONNECT_ERR, NET_RELAY_STATUS_OK, NET_RELAY_STATUS_SSRF_BLOCKED,
};
use std::collections::VecDeque;
use std::fs::File;
use std::io::{self, Read, Write};
use std::mem::{size_of, MaybeUninit};
use std::net::SocketAddr;
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::net::UnixStream;
use std::sync::{mpsc, Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use crate::sys::{lock_or_recover, wait_or_recover};
use crate::unix_util::{constant_time_eq_bytes, verify_peer_uid};

use super::ssrf::HostNicCache;
use super::NetRelayConfig;

pub(crate) const BROKER_WORKERS: usize = 2;
const BROKER_QUEUE_CAP: usize = 256;
const BROKER_IO_TIMEOUT: Duration = Duration::from_secs(5);
const BROKER_IDLE_CLOSE: Duration = Duration::from_secs(60);
const BROKER_BOUNCE_RETRY_DELAY: Duration = Duration::from_millis(150);
const TOKEN_LEN: usize = 64;

enum ConnectError {
    Transient(String),
    Fatal(String),
}

impl ConnectError {
    fn into_string(self) -> String {
        match self {
            Self::Transient(s) | Self::Fatal(s) => s,
        }
    }
}

const _: () = assert!(std::mem::align_of::<usize>() >= std::mem::align_of::<libc::cmsghdr>());

#[derive(Debug)]
pub(crate) struct MintReply {
    pub status: u8,
    pub net_gen: u32,
    pub fd: Option<OwnedFd>,
}

pub(crate) enum BrokerJob {
    MintTcp {
        flow_id: u64,
        inst_id: u32,
        orig_dst: SocketAddr,
    },
    MintUdpEim {
        session_id: u64,
        inst_id: u32,
        af: u8,
    },
    RefreshNics {
        force: bool,
    },
}

#[derive(Debug)]
pub(crate) enum BrokerResult {
    TcpMinted {
        flow_id: u64,
        res: Result<MintReply, String>,
    },
    UdpMinted {
        session_id: u64,
        res: Result<MintReply, String>,
    },
}

/// Encode the fixed 24-byte broker request:
/// `[op(1) | inst_id(4 BE) | af(1) | ip(16) | port(2 BE)]`.
pub(crate) fn encode_mint_request(op: u8, inst_id: u32, target: Option<SocketAddr>, af_override: u8) -> [u8; 24] {
    let mut req = [0u8; 24];
    req[0] = op;
    req[1..5].copy_from_slice(&inst_id.to_be_bytes());
    match target {
        Some(SocketAddr::V4(v4)) => {
            req[5] = NET_RELAY_AF_INET;
            req[6..10].copy_from_slice(&v4.ip().octets());
            req[22..24].copy_from_slice(&v4.port().to_be_bytes());
        }
        Some(SocketAddr::V6(v6)) => {
            req[5] = NET_RELAY_AF_INET6;
            req[6..22].copy_from_slice(&v6.ip().octets());
            req[22..24].copy_from_slice(&v6.port().to_be_bytes());
        }
        None => {
            req[5] = af_override;
        }
    }
    req
}

/// Decode the 5-byte fixed reply `[status(1) | net_gen(4 BE)]`.
pub(crate) fn decode_mint_reply_header(hdr: &[u8; 5]) -> (u8, u32) {
    let status = hdr[0];
    let net_gen = u32::from_be_bytes([hdr[1], hdr[2], hdr[3], hdr[4]]);
    (status, net_gen)
}

/// Receive the 5-byte broker reply + optional 1 `SCM_RIGHTS` FD (`MSG_CMSG_CLOEXEC`).
/// Guarantees ZERO FD leaks on `MSG_CTRUNC`, short reads, count mismatches, or error statuses.
pub(crate) fn recv_broker_reply(sock_fd: RawFd) -> Result<MintReply, String> {
    let mut hdr = [0u8; 5];
    let mut got = 0usize;
    let mut received_fds: Vec<OwnedFd> = Vec::new();
    let mut saw_invalid_fd = false;

    let max_fd_bytes = (4 * size_of::<RawFd>()) as u32;
    // SAFETY: `CMSG_SPACE` is a pure size calculation for `max_fd_bytes` of control payload.
    let cmsg_space = unsafe { libc::CMSG_SPACE(max_fd_bytes) } as usize;
    let mut cmsg_buf = vec![0usize; cmsg_space.div_ceil(size_of::<usize>())];
    // SAFETY: `CMSG_LEN(0)` is a pure header-size calculation.
    let base_hdr_len = unsafe { libc::CMSG_LEN(0) } as usize;

    while got < hdr.len() {
        let mut iov = libc::iovec {
            iov_base: hdr[got..].as_mut_ptr().cast::<libc::c_void>(),
            iov_len: hdr.len() - got,
        };
        // SAFETY: `libc::msghdr` is a C POD struct where all-zeroes is valid.
        let mut msg: libc::msghdr = unsafe { MaybeUninit::zeroed().assume_init() };
        msg.msg_iov = &mut iov;
        msg.msg_iovlen = 1 as _;
        msg.msg_control = cmsg_buf.as_mut_ptr().cast::<libc::c_void>();
        msg.msg_controllen = cmsg_space as _;

        // SAFETY: `sock_fd` is a valid connected Unix socket and `msg`/`iov`/`cmsg_buf` are live.
        let n = unsafe { libc::recvmsg(sock_fd, &mut msg, libc::MSG_CMSG_CLOEXEC) };
        if n < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(format!("broker recvmsg failed: {err}"));
        }
        if n == 0 {
            return Err("broker recvmsg EOF".into());
        }

        // Extract and immediately wrap EVERY delivered FD in `OwnedFd` so any early return
        // closes every descriptor cleanly.
        // SAFETY: `cmsg_buf` is `Vec<usize>` (aligned >= `align_of::<cmsghdr>()`) and kernel
        // bounded `msg.msg_controllen <= cmsg_space`.
        unsafe {
            let mut cm = libc::CMSG_FIRSTHDR(&msg);
            while !cm.is_null() {
                if (*cm).cmsg_level == libc::SOL_SOCKET && (*cm).cmsg_type == libc::SCM_RIGHTS {
                    let clen = (*cm).cmsg_len as usize;
                    if clen >= base_hdr_len {
                        let count = (clen - base_hdr_len) / size_of::<RawFd>();
                        let data_ptr = libc::CMSG_DATA(cm);
                        for i in 0..count {
                            let mut raw: RawFd = -1;
                            std::ptr::copy_nonoverlapping(
                                data_ptr.add(i * size_of::<RawFd>()),
                                (&mut raw as *mut RawFd).cast::<u8>(),
                                size_of::<RawFd>(),
                            );
                            if raw >= 0 {
                                received_fds.push(OwnedFd::from_raw_fd(raw));
                            } else {
                                saw_invalid_fd = true;
                            }
                        }
                    }
                }
                cm = libc::CMSG_NXTHDR(&msg, cm);
            }
        }

        if (msg.msg_flags & libc::MSG_CTRUNC) != 0 {
            return Err("broker reply control message truncated (MSG_CTRUNC)".into());
        }
        got += n as usize;
    }

    if saw_invalid_fd {
        return Err("broker reply delivered invalid negative FD".into());
    }

    let (status, net_gen) = decode_mint_reply_header(&hdr);
    if status == NET_RELAY_STATUS_OK {
        if received_fds.len() != 1 {
            return Err(format!(
                "broker OK reply expected 1 FD, received {}",
                received_fds.len()
            ));
        }
        let fd = received_fds.pop();
        Ok(MintReply {
            status,
            net_gen,
            fd,
        })
    } else {
        // Drop any unexpected FDs cleanly before returning non-OK status.
        drop(received_fds);
        Ok(MintReply {
            status,
            net_gen,
            fd: None,
        })
    }
}

struct PersistentBrokerConn {
    stream: UnixStream,
    sock_path: String,
    token: String,
    expected_app_uid: u32,
}

impl Drop for PersistentBrokerConn {
    fn drop(&mut self) {
        crate::unix_util::zeroize_string(&mut self.token);
    }
}

impl PersistentBrokerConn {
    fn matches_cfg(&self, cfg: &NetRelayConfig) -> bool {
        self.expected_app_uid == cfg.expected_app_uid
            && self.sock_path == cfg.sock_path
            && constant_time_eq_bytes(self.token.as_bytes(), cfg.token.as_bytes())
    }

    fn connect(cfg: &NetRelayConfig) -> Result<Self, ConnectError> {
        if cfg.token.len() != TOKEN_LEN {
            return Err(ConnectError::Fatal(format!(
                "invalid net_relay token length {} (expected {TOKEN_LEN})",
                cfg.token.len()
            )));
        }
        let mut stream = UnixStream::connect(&cfg.sock_path).map_err(|e| {
            let msg = format!("connect {} failed: {e}", cfg.sock_path);
            let is_transient = matches!(
                e.kind(),
                io::ErrorKind::ConnectionRefused | io::ErrorKind::NotFound
            ) || matches!(
                e.raw_os_error(),
                Some(libc::ECONNREFUSED | libc::ENOENT)
            );
            if is_transient {
                ConnectError::Transient(msg)
            } else {
                ConnectError::Fatal(msg)
            }
        })?;
        let _ = stream.set_read_timeout(Some(BROKER_IO_TIMEOUT));
        let _ = stream.set_write_timeout(Some(BROKER_IO_TIMEOUT));

        verify_peer_uid(stream.as_raw_fd(), cfg.expected_app_uid).map_err(ConnectError::Fatal)?;

        stream
            .write_all(cfg.token.as_bytes())
            .map_err(|e| ConnectError::Fatal(format!("broker auth write failed: {e}")))?;
        let mut echo = [0u8; TOKEN_LEN];
        stream
            .read_exact(&mut echo)
            .map_err(|e| ConnectError::Fatal(format!("broker auth echo read failed: {e}")))?;
        let ok = constant_time_eq_bytes(&echo, cfg.token.as_bytes());
        crate::unix_util::volatile_zeroize_bytes(&mut echo);
        if !ok {
            return Err(ConnectError::Fatal("broker mutual auth token mismatch".into()));
        }

        Ok(Self {
            stream,
            sock_path: cfg.sock_path.clone(),
            token: cfg.token.clone(),
            expected_app_uid: cfg.expected_app_uid,
        })
    }

    fn request(&mut self, req: &[u8; 24]) -> Result<MintReply, String> {
        self.stream
            .write_all(req)
            .map_err(|e| format!("broker request write failed: {e}"))?;
        recv_broker_reply(self.stream.as_raw_fd())
    }
}

struct SharedQueue {
    jobs: VecDeque<BrokerJob>,
    closed: bool,
}

/// 4-worker Host-NetNS persistent `AF_UNIX` broker pool.
pub(crate) struct BrokerPool {
    queue: Arc<(Mutex<SharedQueue>, Condvar)>,
    workers: Mutex<Vec<JoinHandle<()>>>,
}

impl BrokerPool {
    pub(crate) fn start(
        inst_id: u32,
        relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
        host_nic_cache: Arc<HostNicCache>,
        res_tx: mpsc::Sender<BrokerResult>,
        wake_wr: Arc<Mutex<Option<File>>>,
    ) -> Result<Self, String> {
        let queue = Arc::new((
            Mutex::new(SharedQueue {
                jobs: VecDeque::with_capacity(64),
                closed: false,
            }),
            Condvar::new(),
        ));

        let mut workers = Vec::with_capacity(BROKER_WORKERS);
        for idx in 0..BROKER_WORKERS {
            let q = Arc::clone(&queue);
            let cfg_ref = Arc::clone(&relay_cfg);
            let nic_ref = Arc::clone(&host_nic_cache);
            let tx = res_tx.clone();
            let wk = Arc::clone(&wake_wr);
            let h = thread::Builder::new()
                .name(format!("tproxy-brk-{inst_id}-{idx}"))
                .spawn(move || worker_loop(q, cfg_ref, nic_ref, tx, wk))
                .map_err(|e| format!("spawn broker worker {idx} failed: {e}"))?;
            workers.push(h);
        }

        Ok(Self {
            queue,
            workers: Mutex::new(workers),
        })
    }

    /// Enqueue a job without blocking the container-NetNS `epoll` loop.
    pub(crate) fn submit(&self, job: BrokerJob) -> bool {
        let (lock, cv) = &*self.queue;
        let mut q = lock_or_recover(lock);
        if q.closed || q.jobs.len() >= BROKER_QUEUE_CAP {
            return false;
        }
        q.jobs.push_back(job);
        cv.notify_one();
        true
    }

    pub(crate) fn stop(&self) {
        {
            let (lock, cv) = &*self.queue;
            let mut q = lock_or_recover(lock);
            q.closed = true;
            q.jobs.clear();
            cv.notify_all();
        }
        let mut guard = lock_or_recover(&self.workers);
        for h in guard.drain(..) {
            let _ = h.join();
        }
    }
}

impl Drop for BrokerPool {
    fn drop(&mut self) {
        self.stop();
    }
}

fn wake_epoll(wake_wr: &Arc<Mutex<Option<File>>>) {
    let mut guard = lock_or_recover(wake_wr);
    if let Some(ref mut f) = *guard {
        let _ = f.write_all(b"B");
    }
}

/// Connect to the App broker socket on a dedicated `tproxy-brk-*` worker thread (NEVER on the
/// main `epoll` thread). On transient `ECONNREFUSED`/`ENOENT` (brief Android `START_STICKY` FGS
/// restart), performs at most ONE bounded 150ms sleep and re-reads `relay_cfg` before retrying.
fn connect_with_bounce_retry(
    relay_cfg: &Arc<Mutex<Option<NetRelayConfig>>>,
    bounce_retried: &mut bool,
) -> Result<Option<PersistentBrokerConn>, String> {
    let cfg = match lock_or_recover(relay_cfg).as_ref() {
        Some(c) => c.clone(),
        None => return Ok(None),
    };
    match PersistentBrokerConn::connect(&cfg) {
        Ok(c) => Ok(Some(c)),
        Err(ConnectError::Fatal(msg)) => Err(msg),
        Err(ConnectError::Transient(msg)) => {
            if *bounce_retried {
                return Err(msg);
            }
            *bounce_retried = true;
            thread::sleep(BROKER_BOUNCE_RETRY_DELAY);
            let refreshed = match lock_or_recover(relay_cfg).as_ref() {
                Some(c) => c.clone(),
                None => return Ok(None),
            };
            PersistentBrokerConn::connect(&refreshed)
                .map(Some)
                .map_err(ConnectError::into_string)
        }
    }
}

fn execute_with_reconnect(
    conn: &mut Option<PersistentBrokerConn>,
    relay_cfg: &Arc<Mutex<Option<NetRelayConfig>>>,
    req: &[u8; 24],
) -> Result<MintReply, String> {
    let cfg = {
        let guard = lock_or_recover(relay_cfg);
        match guard.as_ref() {
            Some(c) => c.clone(),
            None => {
                return Ok(MintReply {
                    status: NET_RELAY_STATUS_CONNECT_ERR,
                    net_gen: 0,
                    fd: None,
                });
            }
        }
    };

    // Drop stale connection if App restarted with a new socket path or token.
    if let Some(ref existing) = *conn {
        if !existing.matches_cfg(&cfg) {
            *conn = None;
        }
    }

    let mut bounce_retried = false;
    let had_existing = conn.is_some();
    if conn.is_none() {
        match connect_with_bounce_retry(relay_cfg, &mut bounce_retried)? {
            Some(fresh) => *conn = Some(fresh),
            None => {
                return Ok(MintReply {
                    status: NET_RELAY_STATUS_CONNECT_ERR,
                    net_gen: 0,
                    fd: None,
                });
            }
        }
    }

    if let Some(ref mut active) = *conn {
        match active.request(req) {
            Ok(reply) => return Ok(reply),
            Err(first_err) => {
                *conn = None;
                if !had_existing {
                    return Err(first_err);
                }
            }
        }
    }

    // Auto-reconnect once on EOF/EPIPE of a previously persistent connection (with bounded 150ms
    // retry if App's FGS is mid-restart and briefly returns ECONNREFUSED/ENOENT).
    let mut fresh = match connect_with_bounce_retry(relay_cfg, &mut bounce_retried)? {
        Some(c) => c,
        None => {
            return Ok(MintReply {
                status: NET_RELAY_STATUS_CONNECT_ERR,
                net_gen: 0,
                fd: None,
            });
        }
    };
    let reply = fresh.request(req)?;
    *conn = Some(fresh);
    Ok(reply)
}

fn worker_loop(
    queue: Arc<(Mutex<SharedQueue>, Condvar)>,
    relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    host_nic_cache: Arc<HostNicCache>,
    res_tx: mpsc::Sender<BrokerResult>,
    wake_wr: Arc<Mutex<Option<File>>>,
) {
    let mut conn: Option<PersistentBrokerConn> = None;

    loop {
        let job = {
            let (lock, cv) = &*queue;
            let mut q = lock_or_recover(lock);
            while !q.closed && q.jobs.is_empty() {
                if conn.is_some() {
                    let (next_q, timed_out) = match cv.wait_timeout(q, BROKER_IDLE_CLOSE) {
                        Ok((g, tr)) => (g, tr.timed_out()),
                        Err(p) => {
                            let (g, tr) = p.into_inner();
                            (g, tr.timed_out())
                        }
                    };
                    q = next_q;
                    if timed_out && q.jobs.is_empty() {
                        // Release idle App broker slot so dormant containers hold 0 channels.
                        conn = None;
                    }
                } else {
                    q = wait_or_recover(cv, q);
                }
            }
            if q.closed {
                break;
            }
            match q.jobs.pop_front() {
                Some(j) => j,
                None => continue,
            }
        };

        match job {
            BrokerJob::RefreshNics { force } => {
                if force {
                    host_nic_cache.force_refresh_in_host_netns();
                } else {
                    host_nic_cache.refresh_in_host_netns();
                }
            }
            BrokerJob::MintTcp {
                flow_id,
                inst_id,
                orig_dst,
            } => {
                host_nic_cache.refresh_in_host_netns();
                let res = if host_nic_cache.is_disallowed_ip(orig_dst.ip()) {
                    Ok(MintReply {
                        status: NET_RELAY_STATUS_SSRF_BLOCKED,
                        net_gen: 0,
                        fd: None,
                    })
                } else {
                    let req = encode_mint_request(NET_RELAY_OP_MINT_TCP, inst_id, Some(orig_dst), 0);
                    execute_with_reconnect(&mut conn, &relay_cfg, &req)
                };
                if res_tx.send(BrokerResult::TcpMinted { flow_id, res }).is_ok() {
                    wake_epoll(&wake_wr);
                }
            }
            BrokerJob::MintUdpEim {
                session_id,
                inst_id,
                af,
            } => {
                host_nic_cache.refresh_in_host_netns();
                let req = encode_mint_request(NET_RELAY_OP_MINT_UDP_EIM, inst_id, None, af);
                let res = execute_with_reconnect(&mut conn, &relay_cfg, &req);
                if res_tx
                    .send(BrokerResult::UdpMinted { session_id, res })
                    .is_ok()
                {
                    wake_epoll(&wake_wr);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::net::UnixListener;

    #[test]
    fn bounce_retry_recovers_from_brief_enoent_during_fgs_restart() {
        let dir = std::env::temp_dir().join(format!("aegis_brk_bounce_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let sock_path = dir.join("net_relay.sock");
        let sock_str = sock_path.to_string_lossy().into_owned();
        let token = "a".repeat(TOKEN_LEN);
        // SAFETY: `geteuid(2)` takes no arguments and always succeeds.
        let my_uid = unsafe { libc::geteuid() };

        let srv_path = sock_path.clone();
        let srv_token = token.clone();
        let srv = thread::spawn(move || {
            // Simulate brief ~40ms FGS restart gap before net_relay.sock is re-bound.
            thread::sleep(Duration::from_millis(40));
            let listener = UnixListener::bind(&srv_path).unwrap();
            let (mut stream, _) = listener.accept().unwrap();
            let mut tok_buf = [0u8; TOKEN_LEN];
            stream.read_exact(&mut tok_buf).unwrap();
            assert_eq!(&tok_buf, srv_token.as_bytes());
            stream.write_all(&tok_buf).unwrap();
            let mut req_buf = [0u8; 24];
            stream.read_exact(&mut req_buf).unwrap();
            // Reply with CONNECT_ERR (0 FD required) to verify end-to-end roundtrip.
            let reply = [NET_RELAY_STATUS_CONNECT_ERR, 0, 0, 0, 42];
            stream.write_all(&reply).unwrap();
        });

        let relay_cfg = Arc::new(Mutex::new(Some(NetRelayConfig {
            sock_path: sock_str,
            token,
            expected_app_uid: my_uid,
        })));
        let mut conn: Option<PersistentBrokerConn> = None;
        let req = encode_mint_request(NET_RELAY_OP_MINT_UDP_EIM, 1, None, NET_RELAY_AF_INET);
        let reply = execute_with_reconnect(&mut conn, &relay_cfg, &req).unwrap();
        assert_eq!(reply.status, NET_RELAY_STATUS_CONNECT_ERR);
        assert_eq!(reply.net_gen, 42);
        let _ = srv.join();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
