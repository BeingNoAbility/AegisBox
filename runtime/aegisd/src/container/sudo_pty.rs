//! Isolated `0600 root:root` nested container PTY pump for interactive foreground `su`/`sudo`.
//! Uses a 2-step `0x06` handshake barrier, single-thread `poll()` I/O pump, framed `[0x02, cols, rows]`
//! `SIGWINCH` resizing, bounded exit output draining, and NEVER mutates `O_NONBLOCK` on `fds[0..2]`.

use aegis_proto::{SudoProxyRequest, SudoProxyResponse};
use std::collections::VecDeque;
use std::io::Write;
use std::mem::MaybeUninit;
use std::os::unix::io::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::sync::Arc;
use std::time::{Duration, Instant};

use crate::sys::{fcntl_set_nonblocking, read_fd, write_fd};

use super::pty::allocate_container_pty;
use super::sudo_srv::{
    read_wait_fd_exit_code, recv_nonblock, send_lane_b_signal, send_sudo_resp, try_reap_child,
    wait_bounded_reap,
};
use super::{ContainerRuntime, SpawnHandle};

const SUDO_PTY_ACK: u8 = 0x06;
const SUDO_PTY_RESIZE_TAG: u8 = 0x02;
const MAX_TO_MASTER_BUF: usize = 16 * 1024;
const MAX_TO_STDOUT_BUF: usize = 64 * 1024;
const STDOUT_WRITE_CHUNK: usize = 1024;
const EXIT_DRAIN_BUDGET_MS: u64 = 50;
const EXIT_DRAIN_MAX_BYTES: usize = 64 * 1024;

#[allow(clippy::too_many_arguments)]
pub(super) fn serve_sudo_pty_session(
    rt: &Arc<ContainerRuntime>,
    inst_id: u32,
    leader_pid: i32,
    req: &SudoProxyRequest,
    safe_env: &[String],
    fds: [OwnedFd; 3],
    pre_buf: Vec<u8>,
    stream: &mut UnixStream,
) {
    let cols = if req.cols == 0 { 80 } else { req.cols.clamp(10, 1000) };
    let rows = if req.rows == 0 { 24 } else { req.rows.clamp(4, 500) };

    let (master_raw, slave_raw) = match allocate_container_pty(leader_pid, 0, 0o600, cols, rows) {
        Ok(pair) => pair,
        Err(e) => {
            drop(fds);
            send_sudo_resp(
                stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 126,
                    error: Some(format!("allocate nested sudo pty failed: {e}")),
                },
            );
            return;
        }
    };
    // SAFETY: `allocate_container_pty` delegates to `recv_2_fds`, which verifies both returned
    // descriptors are `>= 0` and freshly installed exclusively owned FDs in this process.
    let (master_fd, slave_fd) =
        unsafe { (OwnedFd::from_raw_fd(master_raw), OwnedFd::from_raw_fd(slave_raw)) };

    // Inherit outer terminal erase character & UTF-8 input mode on inner slave
    let mut outer_t = MaybeUninit::<libc::termios>::uninit();
    let mut inner_t = MaybeUninit::<libc::termios>::uninit();
    // SAFETY: `fds[0]` and `slave_fd` are live open FDs; `outer_t` and `inner_t` point to writable
    // stack `libc::termios` storage, each guaranteed initialized when `tcgetattr` returns 0.
    unsafe {
        if libc::tcgetattr(fds[0].as_raw_fd(), outer_t.as_mut_ptr()) == 0
            && libc::tcgetattr(slave_fd.as_raw_fd(), inner_t.as_mut_ptr()) == 0
        {
            let outer_t = outer_t.assume_init();
            let mut inner_t = inner_t.assume_init();
            inner_t.c_cc[libc::VERASE] = outer_t.c_cc[libc::VERASE];
            if (outer_t.c_iflag & libc::IUTF8) != 0 {
                inner_t.c_iflag |= libc::IUTF8;
            }
            let _ = libc::tcsetattr(slave_fd.as_raw_fd(), libc::TCSANOW, &inner_t);
        }
    }

    // Step 1 of 2-step barrier: notify client that policy passed and nested PTY is ready
    if stream.write_all(&[SUDO_PTY_ACK]).is_err() || stream.flush().is_err() {
        return;
    }

    // Step 2 of 2-step barrier: wait for client's 0x06 ack (client is now in raw mode)
    let mut ctrl_rx: VecDeque<u8> = VecDeque::from(pre_buf);
    let mut got_client_ack = false;
    let ack_deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < ack_deadline {
        if let Some(b) = ctrl_rx.pop_front() {
            if b == SUDO_PTY_ACK {
                got_client_ack = true;
                break;
            }
            continue;
        }
        let mut pfd = libc::pollfd {
            fd: stream.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid 1-element stack `libc::pollfd` watching the live client socket.
        let rc = unsafe { libc::poll(&mut pfd, 1, 50) };
        if rc < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break;
        }
        if rc == 0 {
            continue;
        }
        if (pfd.revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
            let mut tmp = [0u8; 64];
            let n = recv_nonblock(stream.as_fd(), &mut tmp);
            if n <= 0 {
                break;
            }
            ctrl_rx.extend(&tmp[..n as usize]);
        }
    }
    if !got_client_ack {
        return;
    }

    let slave_raw_fd = slave_fd.as_raw_fd();
    let spawn_res = rt.spawn_in_container(
        inst_id,
        true, // Lane B (UID 0)!
        &req.argv,
        &req.cwd,
        safe_env,
        [slave_raw_fd, slave_raw_fd, slave_raw_fd],
        true, // Own controlling terminal (/dev/tty + real job control)!
    );
    drop(slave_fd);

    let handle = match spawn_res {
        Ok(h) => h,
        Err(e) => {
            drop(master_fd);
            drop(fds);
            send_sudo_resp(
                stream,
                &SudoProxyResponse {
                    ok: false,
                    exit_code: 126,
                    error: Some(e),
                },
            );
            return;
        }
    };

    // Set O_NONBLOCK ONLY on private inner master_fd — NEVER on shared outer fds[0..2]!
    let _ = fcntl_set_nonblocking(master_fd.as_fd());

    let exit_code = pump_sudo_pty_child(
        handle,
        master_fd.as_fd(),
        fds[0].as_fd(),
        fds[1].as_fd(),
        stream,
        &mut ctrl_rx,
    );

    drop(master_fd);
    drop(fds);

    send_sudo_resp(
        stream,
        &SudoProxyResponse {
            ok: true,
            exit_code,
            error: None,
        },
    );
}

/// Parse complete 5-byte `[0x02, cols_hi, cols_lo, rows_hi, rows_lo]` resize frames from `buf`.
pub(crate) fn consume_pty_resize_frames(buf: &mut VecDeque<u8>) -> Vec<(u16, u16)> {
    let mut out = Vec::new();
    while let Some(&first) = buf.front() {
        if first != SUDO_PTY_RESIZE_TAG {
            buf.pop_front();
            continue;
        }
        if buf.len() < 5 {
            break;
        }
        let (Some(_), Some(c_hi), Some(c_lo), Some(r_hi), Some(r_lo)) = (
            buf.pop_front(),
            buf.pop_front(),
            buf.pop_front(),
            buf.pop_front(),
            buf.pop_front(),
        ) else {
            break;
        };
        let cols = u16::from_be_bytes([c_hi, c_lo]).clamp(10, 1000);
        let rows = u16::from_be_bytes([r_hi, r_lo]).clamp(4, 500);
        out.push((cols, rows));
    }
    out
}

fn apply_master_winsize(master_fd: BorrowedFd<'_>, cols: u16, rows: u16) {
    let ws = libc::winsize {
        ws_row: rows.clamp(4, 500),
        ws_col: cols.clamp(10, 1000),
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: `master_fd` is a live PTY master FD and `&ws` points to a valid initialized `libc::winsize`.
    unsafe {
        let _ = libc::ioctl(master_fd.as_raw_fd(), libc::TIOCSWINSZ as _, &ws);
    }
}

fn flush_queue_to_fd_chunked(fd: BorrowedFd<'_>, queue: &mut VecDeque<u8>, max_chunk: usize) -> bool {
    if queue.is_empty() {
        return true;
    }
    let slice = queue.as_slices().0;
    let take = slice.len().min(max_chunk);
    if take == 0 {
        return true;
    }
    match write_fd(fd, &slice[..take]) {
        Ok(n) if n > 0 => {
            queue.drain(..n);
            true
        }
        Ok(_) => false,
        Err(e) => {
            let raw = e.raw_os_error().unwrap_or(0);
            raw == libc::EINTR || raw == libc::EAGAIN || raw == libc::EWOULDBLOCK
        }
    }
}

fn drain_master_output_bounded(
    master_fd: BorrowedFd<'_>,
    master_closed: bool,
    outer_stdout: BorrowedFd<'_>,
    to_stdout: &mut VecDeque<u8>,
) {
    let deadline = Instant::now() + Duration::from_millis(EXIT_DRAIN_BUDGET_MS);
    let mut drained = 0usize;
    let mut tmp = [0u8; 4096];

    while !master_closed && Instant::now() < deadline && drained < EXIT_DRAIN_MAX_BYTES {
        let mut pfd = libc::pollfd {
            fd: master_fd.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid 1-element stack `libc::pollfd` watching the live PTY master FD.
        let rc = unsafe { libc::poll(&mut pfd, 1, 15) };
        if rc <= 0 {
            break;
        }
        if (pfd.revents & libc::POLLIN) != 0 {
            let max_read = tmp.len().min(EXIT_DRAIN_MAX_BYTES - drained);
            match read_fd(master_fd, &mut tmp[..max_read]) {
                Ok(n) if n > 0 => {
                    to_stdout.extend(&tmp[..n]);
                    drained += n;
                }
                _ => break,
            }
        } else {
            break;
        }
    }

    let flush_deadline = Instant::now() + Duration::from_millis(EXIT_DRAIN_BUDGET_MS);
    while !to_stdout.is_empty() && Instant::now() < flush_deadline {
        let mut pfd = libc::pollfd {
            fd: outer_stdout.as_raw_fd(),
            events: libc::POLLOUT,
            revents: 0,
        };
        // SAFETY: `pfd` is a valid 1-element stack `libc::pollfd` watching the live outer stdout FD.
        let rc = unsafe { libc::poll(&mut pfd, 1, 20) };
        if rc <= 0 || (pfd.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
            break;
        }
        if (pfd.revents & libc::POLLOUT) != 0
            && !flush_queue_to_fd_chunked(outer_stdout, to_stdout, STDOUT_WRITE_CHUNK)
        {
            break;
        }
    }
}

/// Returns true when a PTY `master_fd` poll event or read result indicates all slave FDs closed
/// (`POLLHUP`/`POLLERR` without pending `POLLIN`, `read == 0`, or non-transient error like `EIO`).
pub(crate) fn is_master_pty_hangup(revents: libc::c_short) -> bool {
    (revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0
        && (revents & libc::POLLIN) == 0
}

fn pump_sudo_pty_child(
    handle: SpawnHandle,
    master_fd: BorrowedFd<'_>,
    outer_stdin: BorrowedFd<'_>,
    outer_stdout: BorrowedFd<'_>,
    stream: &UnixStream,
    ctrl_rx: &mut VecDeque<u8>,
) -> i32 {
    let pid = handle.pid;
    let mut wait_fd = handle.wait_fd;
    let sfd = stream.as_raw_fd();
    let master_raw = master_fd.as_raw_fd();
    let stdin_raw = outer_stdin.as_raw_fd();
    let stdout_raw = outer_stdout.as_raw_fd();
    let mut to_master: VecDeque<u8> = VecDeque::with_capacity(4096);
    let mut to_stdout: VecDeque<u8> = VecDeque::with_capacity(8192);
    let mut peer_closed = false;
    let mut master_closed = false;
    let mut buf = [0u8; 4096];

    for (c, r) in consume_pty_resize_frames(ctrl_rx) {
        apply_master_winsize(master_fd, c, r);
    }

    loop {
        if let Some(code) = try_reap_child(pid, &mut wait_fd) {
            drain_master_output_bounded(master_fd, master_closed, outer_stdout, &mut to_stdout);
            return code;
        }

        let mut pfds = [
            libc::pollfd {
                fd: if master_closed { -1 } else { stdin_raw },
                events: if !master_closed && to_master.len() < MAX_TO_MASTER_BUF {
                    libc::POLLIN
                } else {
                    0
                },
                revents: 0,
            },
            libc::pollfd {
                fd: stdout_raw,
                events: if !to_stdout.is_empty() { libc::POLLOUT } else { 0 },
                revents: 0,
            },
            libc::pollfd {
                fd: if master_closed { -1 } else { master_raw },
                events: if master_closed {
                    0
                } else {
                    (if to_stdout.len() < MAX_TO_STDOUT_BUF { libc::POLLIN } else { 0 })
                        | (if !to_master.is_empty() { libc::POLLOUT } else { 0 })
                },
                revents: 0,
            },
            libc::pollfd {
                fd: sfd,
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: wait_fd.unwrap_or(-1),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        let nfds: libc::nfds_t = if wait_fd.is_some() { 5 } else { 4 };
        // SAFETY: `pfds` has 5 initialized `libc::pollfd` entries and `nfds` is 4 or 5 (`<= pfds.len()`).
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), nfds, 30) };

        if rc > 0 {
            if wait_fd.is_some()
                && (pfds[4].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0
            {
                if let Some(wfd) = wait_fd.take() {
                    let code = read_wait_fd_exit_code(wfd);
                    drain_master_output_bounded(master_fd, master_closed, outer_stdout, &mut to_stdout);
                    return code;
                }
            }

            if (pfds[1].revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
                peer_closed = true;
            }

            if !master_closed {
                if (pfds[2].revents & libc::POLLIN) != 0 {
                    let max_read = buf.len().min(MAX_TO_STDOUT_BUF.saturating_sub(to_stdout.len()));
                    match read_fd(master_fd, &mut buf[..max_read]) {
                        Ok(n) if n > 0 => to_stdout.extend(&buf[..n]),
                        Ok(_) => {
                            master_closed = true;
                            to_master.clear();
                        }
                        Err(e) => {
                            let raw = e.raw_os_error().unwrap_or(0);
                            if raw != libc::EINTR && raw != libc::EAGAIN && raw != libc::EWOULDBLOCK
                            {
                                master_closed = true;
                                to_master.clear();
                            }
                        }
                    }
                } else if is_master_pty_hangup(pfds[2].revents) {
                    master_closed = true;
                    to_master.clear();
                }
            }

            if (pfds[1].revents & libc::POLLOUT) != 0
                && !to_stdout.is_empty()
                && !flush_queue_to_fd_chunked(outer_stdout, &mut to_stdout, STDOUT_WRITE_CHUNK)
            {
                peer_closed = true;
            }

            if !master_closed {
                if (pfds[0].revents & libc::POLLIN) != 0 {
                    let avail = MAX_TO_MASTER_BUF.saturating_sub(to_master.len()).min(buf.len());
                    if avail > 0 {
                        match read_fd(outer_stdin, &mut buf[..avail]) {
                            Ok(n) if n > 0 => to_master.extend(&buf[..n]),
                            Ok(_) => peer_closed = true,
                            Err(_) => {}
                        }
                    }
                } else if (pfds[0].revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
                    peer_closed = true;
                }

                if !master_closed
                    && (pfds[2].revents & libc::POLLOUT) != 0
                    && !to_master.is_empty()
                    && !flush_queue_to_fd_chunked(master_fd, &mut to_master, 4096)
                {
                    master_closed = true;
                    to_master.clear();
                }
            }

            let srev = pfds[3].revents;
            if (srev & libc::POLLIN) != 0 {
                let mut rx = [0u8; 64];
                let n = recv_nonblock(stream.as_fd(), &mut rx);
                if n > 0 {
                    ctrl_rx.extend(&rx[..n as usize]);
                    for (c, r) in consume_pty_resize_frames(ctrl_rx) {
                        if !master_closed {
                            apply_master_winsize(master_fd, c, r);
                        }
                    }
                } else if n == 0 {
                    peer_closed = true;
                }
            } else if (srev & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
                peer_closed = true;
            }
        }

        if peer_closed {
            // Also notify any job-controlled foreground child process group on inner PTY!
            // SAFETY: `master_fd` is a live PTY master FD; `tcgetpgrp` takes only a scalar FD.
            let fg_pgid = unsafe { libc::tcgetpgrp(master_raw) };
            if fg_pgid > 1 && fg_pgid != pid {
                send_lane_b_signal(fg_pgid, libc::SIGHUP);
            }
            send_lane_b_signal(pid, libc::SIGHUP);
            if let Some(code) = wait_bounded_reap(pid, &mut wait_fd, 150) {
                return code;
            }
            if fg_pgid > 1 && fg_pgid != pid {
                send_lane_b_signal(fg_pgid, libc::SIGTERM);
            }
            send_lane_b_signal(pid, libc::SIGTERM);
            if let Some(code) = wait_bounded_reap(pid, &mut wait_fd, 150) {
                return code;
            }
            if fg_pgid > 1 && fg_pgid != pid {
                send_lane_b_signal(fg_pgid, libc::SIGKILL);
            }
            send_lane_b_signal(pid, libc::SIGKILL);
            return SpawnHandle { pid, wait_fd }.wait_exit_code();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resize_frame_parser_handles_0x03_bytes_clamping_and_partial_frames() {
        let mut buf = VecDeque::new();
        buf.extend([0x02u8, 0x01, 0x03, 0x00, 0x2A]);
        buf.extend([0x99u8, 0x02, 0x07, 0xD0, 0x00, 0x01]);
        buf.extend([0x02u8, 0x00, 0x50]);

        let frames = consume_pty_resize_frames(&mut buf);
        assert_eq!(frames, vec![(259, 42), (1000, 4)]);
        assert_eq!(buf.len(), 3);

        buf.extend([0x00u8, 0x18]);
        assert_eq!(consume_pty_resize_frames(&mut buf), vec![(80, 24)]);
        assert!(buf.is_empty());
    }

    #[test]
    fn master_pty_hangup_detects_pure_hup_without_dropping_unread_pollin() {
        assert!(is_master_pty_hangup(libc::POLLHUP));
        assert!(is_master_pty_hangup(libc::POLLERR));
        // When both POLLIN and POLLHUP are set, unread buffered bytes must be drained first!
        assert!(!is_master_pty_hangup(libc::POLLIN | libc::POLLHUP));
        assert!(!is_master_pty_hangup(libc::POLLIN));
        assert!(!is_master_pty_hangup(0));
    }
}
