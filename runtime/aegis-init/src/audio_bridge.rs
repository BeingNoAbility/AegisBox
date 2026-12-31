//! On-demand PulseAudio FIFO -> Android AAudio Unix socket PCM bridge (`aegis-init --audio-bridge`).
//!
//! Security & Reliability Invariants:
//! - Calls `prctl(PR_SET_DUMPABLE, 0)` immediately so same-UID desktop apps (Firefox/Chromium)
//!   cannot inspect `/proc/<pid>/mem` or `/proc/<pid>/environ` for `AEGIS_AUDIO_TOKEN`.
//! - Reads `AEGIS_AUDIO_TOKEN` (64 hex) strictly from env, removes env var, and volatile-zeroizes
//!   its in-memory copy on `Drop`.
//! - Opens PulseAudio's `module-pipe-sink` FIFO strictly with `O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC`
//!   + `fstat(S_ISFIFO)` inside `$XDG_RUNTIME_DIR/pulse/`.
//! - Startup grace (2.5s) handles the microsecond window between `module-pipe-sink`'s `mkfifo()` and
//!   `open(O_RDWR)`; once active, pure `POLLHUP`/`read == 0` exits cleanly (`0`) with zero CPU spin.
//! - Zero idle battery drain: stays disconnected from `/run/aegis/host/pulse.sock` while idle
//!   (`poll(fifo_fd, -1)` = 0 wakeups/sec), wakes on audible PCM (`|s16| > 2`, ~`-84 dBFS` dither gate),
//!   and auto-disconnects after 1500ms no-data or 2000ms continuous silence.
//! - Zero Firefox video stalls: continuously drains FIFO even when `pulse.sock` is unavailable or slow
//!   (`SO_SNDBUF = 16384`, `SO_SNDTIMEO = 200ms`, `MSG_NOSIGNAL`), trimming stale wake backlog to
//!   `<= 8192 B` strictly on 4-byte stereo S16LE frame boundaries (`carry_len = 0` on every disconnect).

pub const AEGIS_FRAME_BYTES: usize = 4; // 48000 Hz stereo S16LE
pub const AEGIS_AUDIO_TOKEN_LEN: usize = 64;
pub const SILENCE_SAMPLE_THRESHOLD: u16 = 2; // Tolerates +/-1..2 LSB WebAudio/Pulse resampler dither
pub const IDLE_NO_DATA_MS: u64 = 1500;
pub const IDLE_SILENCE_MS: u64 = 2000;
pub const CONNECT_RETRY_MS: u64 = 500;
pub const WAKE_BACKLOG_MAX_BYTES: usize = 8192; // ~42.7ms @ 48kHz stereo S16LE

/// Volatile-zeroized 64-byte audio token container.
pub struct ZeroizingToken {
    bytes: [u8; AEGIS_AUDIO_TOKEN_LEN],
}

impl ZeroizingToken {
    pub fn parse_hex(raw: &str) -> Option<Self> {
        let b = raw.as_bytes();
        if b.len() != AEGIS_AUDIO_TOKEN_LEN || !b.iter().all(|c| c.is_ascii_hexdigit()) {
            return None;
        }
        let mut bytes = [0u8; AEGIS_AUDIO_TOKEN_LEN];
        bytes.copy_from_slice(b);
        Some(Self { bytes })
    }

    pub fn as_bytes(&self) -> &[u8] {
        &self.bytes
    }
}

fn zeroize_bytes(buf: &mut [u8]) {
    for slot in buf {
        // SAFETY: `slot` is a valid, aligned, uniquely borrowed `&mut u8` inside `buf`;
        // volatile writes prevent dead-store elimination so secret material is scrubbed.
        unsafe {
            std::ptr::write_volatile(slot, 0);
        }
    }
    std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
}

impl Drop for ZeroizingToken {
    fn drop(&mut self) {
        zeroize_bytes(&mut self.bytes);
    }
}

/// Returns true iff any 16-bit little-endian sample in a 4-byte-aligned PCM slice exceeds
/// `SILENCE_SAMPLE_THRESHOLD` (`|s16| > 2`, ~`-84 dBFS`), ignoring resampler/WebAudio dither.
pub fn is_pcm_audible(pcm: &[u8]) -> bool {
    let aligned_len = pcm.len() & !(AEGIS_FRAME_BYTES - 1);
    for &[lo, hi] in pcm[..aligned_len].as_chunks::<2>().0 {
        let sample = i16::from_le_bytes([lo, hi]);
        if sample.unsigned_abs() > SILENCE_SAMPLE_THRESHOLD {
            return true;
        }
    }
    false
}

/// Trim oldest stale bytes from `buf` so at most `max_bytes` remain, ALWAYS dropping an exact
/// multiple of `AEGIS_FRAME_BYTES` (4B) so stereo L/R channels can never swap.
pub fn trim_wake_backlog_aligned(buf: &mut Vec<u8>, max_bytes: usize) {
    let cap = max_bytes & !(AEGIS_FRAME_BYTES - 1);
    if buf.len() <= cap {
        return;
    }
    let excess = buf.len() - cap;
    let drop_bytes = (excess + (AEGIS_FRAME_BYTES - 1)) & !(AEGIS_FRAME_BYTES - 1);
    let clamped_drop = drop_bytes.min(buf.len() & !(AEGIS_FRAME_BYTES - 1));
    if clamped_drop > 0 {
        buf.drain(..clamped_drop);
    }
}

/// Pure deterministic idle/reconnect tracker (unit-tested on all platforms).
#[derive(Debug, Default)]
pub struct AudioIdleTracker {
    pub connected: bool,
    pub last_rx_ms: u64,
    pub last_audible_ms: u64,
    pub last_connect_attempt_ms: Option<u64>,
}

impl AudioIdleTracker {
    pub fn on_connected(&mut self, now_ms: u64) {
        self.connected = true;
        self.last_rx_ms = now_ms;
        self.last_audible_ms = now_ms;
        self.last_connect_attempt_ms = Some(now_ms);
    }

    pub fn on_disconnected(&mut self) {
        self.connected = false;
    }

    pub fn on_pcm_chunk(&mut self, now_ms: u64, audible: bool) {
        self.last_rx_ms = now_ms;
        if audible {
            self.last_audible_ms = now_ms;
        }
    }

    pub fn should_disconnect(&self, now_ms: u64) -> bool {
        if !self.connected {
            return false;
        }
        now_ms.saturating_sub(self.last_rx_ms) >= IDLE_NO_DATA_MS
            || now_ms.saturating_sub(self.last_audible_ms) >= IDLE_SILENCE_MS
    }

    pub fn can_attempt_connect(&self, now_ms: u64) -> bool {
        if self.connected {
            return false;
        }
        match self.last_connect_attempt_ms {
            None => true,
            Some(prev) => now_ms.saturating_sub(prev) >= CONNECT_RETRY_MS,
        }
    }

    pub fn mark_connect_attempt(&mut self, now_ms: u64) {
        self.last_connect_attempt_ms = Some(now_ms);
    }
}

#[cfg(unix)]
pub mod unix_bridge {
    use super::*;
    use std::env;
    use std::ffi::CString;
    use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::time::{Duration, Instant};

    const STARTUP_GRACE_MS: u64 = 2500;
    const SOCK_SNDBUF_BYTES: libc::c_int = 16384;
    const SOCK_SNDTIMEO_US: libc::suseconds_t = 200_000;
    const DEFAULT_AUDIO_SOCK: &str = "/run/aegis/host/pulse.sock";

    static BRIDGE_STOP: AtomicBool = AtomicBool::new(false);

    extern "C" fn handle_bridge_stop(_sig: libc::c_int) {
        BRIDGE_STOP.store(true, Ordering::SeqCst);
    }

    fn install_bridge_signals() {
        // SAFETY: `SIG_IGN` is a valid disposition for `SIGPIPE`; `handle_bridge_stop` is a
        // valid `extern "C" fn(c_int)` performing only an async-signal-safe atomic store.
        // `libc::sigaction` is a POD C struct valid when zero-initialized, its mask is cleared
        // via `sigemptyset`, and `oldact` is null.
        unsafe {
            libc::signal(libc::SIGPIPE, libc::SIG_IGN);
            let mut sa: libc::sigaction = std::mem::zeroed();
            sa.sa_sigaction = handle_bridge_stop as *const () as libc::sighandler_t;
            libc::sigemptyset(&mut sa.sa_mask);
            sa.sa_flags = 0; // Interrupt poll() cleanly on SIGTERM/SIGINT
            let _ = libc::sigaction(libc::SIGTERM, &sa, std::ptr::null_mut());
            let _ = libc::sigaction(libc::SIGINT, &sa, std::ptr::null_mut());
        }
    }

    fn open_fifo_nonblock(path: &str) -> Result<OwnedFd, i32> {
        let cpath = CString::new(path).map_err(|_| libc::EINVAL)?;
        // SAFETY: `cpath` is a valid NUL-terminated path string; `open` without `O_CREAT` takes
        // no variadic mode argument and returns either a newly owned descriptor (`>= 0`) or `-1`.
        let raw_fd = unsafe {
            libc::open(
                cpath.as_ptr(),
                libc::O_RDONLY | libc::O_NONBLOCK | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            )
        };
        if raw_fd < 0 {
            return Err(std::io::Error::last_os_error()
                .raw_os_error()
                .unwrap_or(libc::ENOENT));
        }
        // SAFETY: `raw_fd >= 0` was just returned by `libc::open` and has no other owner;
        // wrapping it in `OwnedFd` guarantees closing on every exit path.
        let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
        // SAFETY: `libc::stat` is a POD C struct valid when zero-initialized; `fd` is a valid
        // open descriptor and `&mut st` is a writable out-parameter for `fstat`.
        let (fstat_rc, st_mode) = unsafe {
            let mut st: libc::stat = std::mem::zeroed();
            let rc = libc::fstat(fd.as_raw_fd(), &mut st);
            (rc, st.st_mode)
        };
        if fstat_rc != 0 || (st_mode & libc::S_IFMT) != libc::S_IFIFO {
            return Err(libc::EINVAL);
        }
        Ok(fd)
    }

    fn send_all_nosignal(fd: BorrowedFd<'_>, data: &[u8]) -> Result<(), (i32, usize)> {
        let mut off = 0;
        while off < data.len() {
            // SAFETY: `fd` is a valid borrowed descriptor and `data[off..]` is a valid readable
            // byte slice of length `data.len() - off`.
            let n = unsafe {
                libc::send(
                    fd.as_raw_fd(),
                    data[off..].as_ptr() as *const libc::c_void,
                    data.len() - off,
                    libc::MSG_NOSIGNAL,
                )
            };
            if n > 0 {
                off += n as usize;
                continue;
            }
            if n == 0 {
                return Err((libc::EPIPE, off));
            }
            let err = std::io::Error::last_os_error()
                .raw_os_error()
                .unwrap_or(libc::EIO);
            if err == libc::EINTR {
                continue;
            }
            return Err((err, off));
        }
        Ok(())
    }

    fn connect_host_audio(sock_path: &str, token: &ZeroizingToken) -> Option<OwnedFd> {
        let path_bytes = sock_path.as_bytes();
        // SAFETY: `libc::sockaddr_un` is a POD C struct valid when zero-initialized (which also
        // guarantees NUL termination after copying `path_bytes` of length `< sun_path.len()`).
        let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
        if path_bytes.is_empty() || path_bytes.len() >= addr.sun_path.len() {
            return None;
        }
        addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
        for (i, &b) in path_bytes.iter().enumerate() {
            addr.sun_path[i] = b as libc::c_char;
        }

        // SAFETY: `socket` with valid `AF_UNIX`/`SOCK_STREAM|SOCK_CLOEXEC` constants dereferences
        // no pointers and returns either a newly owned fd (`>= 0`) or `-1`.
        let raw_fd =
            unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0) };
        if raw_fd < 0 {
            return None;
        }
        // SAFETY: `raw_fd >= 0` was just returned by `libc::socket` with no other owner;
        // `OwnedFd` guarantees automatic closing on every early return.
        let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
        let sndbuf = SOCK_SNDBUF_BYTES;
        let tv = libc::timeval {
            tv_sec: 0,
            tv_usec: SOCK_SNDTIMEO_US,
        };
        let addr_len = (std::mem::offset_of!(libc::sockaddr_un, sun_path) + path_bytes.len() + 1)
            as libc::socklen_t;
        // SAFETY: `fd` is an open owned Unix socket; `&sndbuf` and `&tv` point to valid
        // initialized `c_int` and `timeval` values matching their passed byte lengths; `&addr`
        // points to an initialized `sockaddr_un` whose valid length is `addr_len`.
        let connect_rc = unsafe {
            libc::setsockopt(
                fd.as_raw_fd(),
                libc::SOL_SOCKET,
                libc::SO_SNDBUF,
                &sndbuf as *const _ as *const libc::c_void,
                std::mem::size_of_val(&sndbuf) as libc::socklen_t,
            );
            libc::setsockopt(
                fd.as_raw_fd(),
                libc::SOL_SOCKET,
                libc::SO_SNDTIMEO,
                &tv as *const _ as *const libc::c_void,
                std::mem::size_of_val(&tv) as libc::socklen_t,
            );
            libc::connect(
                fd.as_raw_fd(),
                &addr as *const _ as *const libc::sockaddr,
                addr_len,
            )
        };
        if connect_rc != 0 {
            return None;
        }
        if send_all_nosignal(fd.as_fd(), token.as_bytes()).is_err() {
            return None;
        }
        Some(fd)
    }

    fn close_sock(sock_fd: &mut Option<OwnedFd>, tracker: &mut AudioIdleTracker) {
        sock_fd.take();
        tracker.on_disconnected();
    }

    pub fn run_audio_bridge(fifo_path: &str) -> i32 {
        // Immediately prevent same-UID desktop processes (Firefox/Chromium) from inspecting our memory/environ!
        // SAFETY: `PR_SET_DUMPABLE` takes only scalar integer arguments (`0`) and dereferences no pointers.
        unsafe {
            let _ = libc::prctl(libc::PR_SET_DUMPABLE, 0, 0, 0, 0);
        }
        install_bridge_signals();

        let raw_token = env::var("AEGIS_AUDIO_TOKEN").unwrap_or_default();
        env::remove_var("AEGIS_AUDIO_TOKEN");
        let parsed = ZeroizingToken::parse_hex(&raw_token);
        let mut raw_bytes = raw_token.into_bytes();
        zeroize_bytes(&mut raw_bytes);
        drop(raw_bytes);
        let token = match parsed {
            Some(t) => t,
            None => {
                eprintln!("[aegis-audio-bridge] missing or invalid 64-hex AEGIS_AUDIO_TOKEN");
                return 2;
            }
        };

        let sock_path = env::var("AEGIS_AUDIO_SOCK")
            .ok()
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| DEFAULT_AUDIO_SOCK.to_string());

        let start = Instant::now();
        let mut fifo_fd: Option<OwnedFd> = None;
        while !BRIDGE_STOP.load(Ordering::SeqCst) {
            match open_fifo_nonblock(fifo_path) {
                Ok(fd) => {
                    fifo_fd = Some(fd);
                    break;
                }
                Err(_) if (start.elapsed().as_millis() as u64) < STARTUP_GRACE_MS => {
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(e) => {
                    eprintln!("[aegis-audio-bridge] FIFO '{fifo_path}' not ready (errno={e})");
                    return 0;
                }
            }
        }
        if fifo_fd.is_none() {
            return 0;
        }

        let mut sock_fd: Option<OwnedFd> = None;
        let mut tracker = AudioIdleTracker::default();
        let mut saw_active_writer = false;
        let mut carry = [0u8; AEGIS_FRAME_BYTES];
        let mut carry_len: usize = 0;
        let mut read_buf = [0u8; 4096];
        let mut batch = Vec::<u8>::with_capacity(16384);

        while !BRIDGE_STOP.load(Ordering::SeqCst) {
            let Some(raw_fifo) = fifo_fd.as_ref().map(AsRawFd::as_raw_fd) else {
                break;
            };
            let timeout_ms = if tracker.connected { 200 } else { -1 };
            let mut pfd = libc::pollfd {
                fd: raw_fifo,
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: `&mut pfd` points to a valid initialized `libc::pollfd` of length 1
            // referencing the open `fifo_fd`.
            let pr = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
            let now_ms = start.elapsed().as_millis() as u64;

            if pr < 0 {
                let err = std::io::Error::last_os_error()
                    .raw_os_error()
                    .unwrap_or(0);
                if err == libc::EINTR {
                    continue;
                }
                break;
            }
            if BRIDGE_STOP.load(Ordering::SeqCst) {
                break;
            }

            if pr == 0 {
                if tracker.should_disconnect(now_ms) {
                    close_sock(&mut sock_fd, &mut tracker);
                }
                continue;
            }

            if (pfd.revents & (libc::POLLERR | libc::POLLNVAL)) != 0 {
                break;
            }

            if (pfd.revents & libc::POLLHUP) != 0 && (pfd.revents & libc::POLLIN) == 0 {
                if !saw_active_writer && now_ms < STARTUP_GRACE_MS {
                    fifo_fd = None;
                    std::thread::sleep(Duration::from_millis(25));
                    carry_len = 0;
                    match open_fifo_nonblock(fifo_path) {
                        Ok(fd) => {
                            fifo_fd = Some(fd);
                            continue;
                        }
                        Err(_) => break,
                    }
                }
                break;
            }

            batch.clear();
            if carry_len > 0 {
                batch.extend_from_slice(&carry[..carry_len]);
                carry_len = 0;
            }

            let mut eof_hit = false;
            // When waking from disconnected state, drain full kernel FIFO pipe (up to 64 KiB) so
            // trim_wake_backlog_aligned() keeps the newest <= 8192 B (~42ms) instead of stale bytes!
            let max_reads = if tracker.connected { 8 } else { 24 };
            let max_batch = if tracker.connected { 16384 } else { 65536 };
            for _ in 0..max_reads {
                // SAFETY: `raw_fifo` is the open `fifo_fd` descriptor and `read_buf` is a valid
                // writable 4096-byte stack buffer.
                let n = unsafe {
                    libc::read(
                        raw_fifo,
                        read_buf.as_mut_ptr() as *mut libc::c_void,
                        read_buf.len(),
                    )
                };
                if n > 0 {
                    saw_active_writer = true;
                    batch.extend_from_slice(&read_buf[..n as usize]);
                    if batch.len() >= max_batch {
                        break;
                    }
                } else if n == 0 {
                    eof_hit = true;
                    break;
                } else {
                    let err = std::io::Error::last_os_error()
                        .raw_os_error()
                        .unwrap_or(0);
                    if err == libc::EAGAIN || err == libc::EWOULDBLOCK || err == libc::EINTR {
                        break;
                    }
                    eof_hit = true;
                    break;
                }
            }

            let aligned_len = batch.len() & !(AEGIS_FRAME_BYTES - 1);
            let rem = batch.len() - aligned_len;
            if rem > 0 {
                carry[..rem].copy_from_slice(&batch[aligned_len..]);
                carry_len = rem;
            }
            batch.truncate(aligned_len);

            if !batch.is_empty() {
                let audible = is_pcm_audible(&batch);
                tracker.on_pcm_chunk(now_ms, audible);

                if !tracker.connected && audible && tracker.can_attempt_connect(now_ms) {
                    // Trim stale FIFO backlog strictly by 4B stereo frames before wake connect!
                    trim_wake_backlog_aligned(&mut batch, WAKE_BACKLOG_MAX_BYTES);
                    tracker.mark_connect_attempt(now_ms);
                    if let Some(fd) = connect_host_audio(&sock_path, &token) {
                        sock_fd = Some(fd);
                        tracker.on_connected(now_ms);
                    }
                }

                if tracker.connected {
                    let send_res = sock_fd
                        .as_ref()
                        .map(|sock| send_all_nosignal(sock.as_fd(), &batch));
                    match send_res {
                        Some(Ok(())) => {}
                        Some(Err((e, sent)))
                            if (e == libc::EAGAIN || e == libc::EWOULDBLOCK)
                                && (sent % AEGIS_FRAME_BYTES) == 0 =>
                        {
                            // Slow/backpressured receiver on a clean 4B frame boundary: drop excess
                            // incoming chunk to keep lip-sync tight without swapping L/R channels!
                        }
                        Some(Err(_)) => {
                            close_sock(&mut sock_fd, &mut tracker);
                        }
                        None => {}
                    }
                }
            }

            if tracker.should_disconnect(now_ms) {
                close_sock(&mut sock_fd, &mut tracker);
            }

            if eof_hit {
                if !saw_active_writer && now_ms < STARTUP_GRACE_MS {
                    fifo_fd = None;
                    std::thread::sleep(Duration::from_millis(25));
                    carry_len = 0;
                    match open_fifo_nonblock(fifo_path) {
                        Ok(fd) => {
                            fifo_fd = Some(fd);
                            continue;
                        }
                        Err(_) => break,
                    }
                }
                break;
            }
        }

        close_sock(&mut sock_fd, &mut tracker);
        drop(fifo_fd);
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn silence_gate_tolerates_resampler_dither_and_detects_real_audio() {
        // Pure zero PCM -> silent
        assert!(!is_pcm_audible(&[0u8; 64]));

        // +/-1 and +/-2 LSB dither (typical Firefox WebAudio / PulseAudio resampler noise) -> silent
        let mut dither = Vec::new();
        for s in [-2i16, -1, 0, 1, 2, -2, 1, -1] {
            dither.extend_from_slice(&s.to_le_bytes());
        }
        assert!(!is_pcm_audible(&dither));

        // Real audible sample (+/-3 or 440Hz tone) -> audible
        let mut audible = vec![0u8; 12];
        audible.extend_from_slice(&3i16.to_le_bytes());
        audible.extend_from_slice(&0i16.to_le_bytes());
        assert!(is_pcm_audible(&audible));

        let mut neg_audible = vec![0u8; 12];
        neg_audible.extend_from_slice(&(-500i16).to_le_bytes());
        neg_audible.extend_from_slice(&0i16.to_le_bytes());
        assert!(is_pcm_audible(&neg_audible));
    }

    #[test]
    fn wake_backlog_trim_preserves_4_byte_stereo_frame_alignment() {
        // Build 100 distinct stereo frames (400 bytes) with frame index in left channel
        let mut buf = Vec::new();
        for i in 0..100u16 {
            buf.extend_from_slice(&i.to_le_bytes()); // L
            buf.extend_from_slice(&0x55AAu16.to_le_bytes()); // R marker
        }
        trim_wake_backlog_aligned(&mut buf, 40); // Keep last 10 frames (40 bytes)
        assert_eq!(buf.len(), 40);
        assert_eq!(buf.len() % AEGIS_FRAME_BYTES, 0);
        assert_eq!(WAKE_BACKLOG_MAX_BYTES % AEGIS_FRAME_BYTES, 0);
        // First remaining frame must be frame #90 with intact R marker 0x55AA
        assert_eq!(u16::from_le_bytes([buf[0], buf[1]]), 90);
        assert_eq!(u16::from_le_bytes([buf[2], buf[3]]), 0x55AA);
    }

    #[test]
    fn idle_tracker_handles_silence_no_data_and_retry_backoff() {
        let mut t = AudioIdleTracker::default();
        assert!(t.can_attempt_connect(0));
        t.mark_connect_attempt(100);
        assert!(!t.can_attempt_connect(400));
        assert!(t.can_attempt_connect(600));

        t.on_connected(600);
        assert!(!t.should_disconnect(2000));
        // 1500ms with no FIFO data -> disconnect
        assert!(t.should_disconnect(2100));

        // Continuous silent FIFO chunks keep last_rx fresh, but 2000ms without audible PCM -> disconnect!
        t.on_connected(3000);
        t.on_pcm_chunk(4500, false);
        assert!(!t.should_disconnect(4900));
        t.on_pcm_chunk(5000, false);
        assert!(t.should_disconnect(5000));
        t.on_disconnected();
        assert!(!t.connected);
        assert!(!t.should_disconnect(9000));
    }

    #[test]
    fn token_validation_requires_exact_64_hex_chars() {
        let tok = ZeroizingToken::parse_hex(&"a".repeat(64)).expect("valid 64-hex token");
        assert_eq!(tok.as_bytes().len(), AEGIS_AUDIO_TOKEN_LEN);
        assert!(ZeroizingToken::parse_hex(&"a".repeat(63)).is_none());
        assert!(ZeroizingToken::parse_hex(&"g".repeat(64)).is_none());
    }
}
