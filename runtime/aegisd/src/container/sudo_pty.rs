//! Isolated `0600 root:root` nested container PTY pump for interactive foreground `su`/`sudo`.
//! Uses a 2-step `0x06` handshake barrier, single-thread `poll()` I/O pump, framed `[0x02, cols, rows]`
//! `SIGWINCH` resizing, bounded exit output draining, and NEVER mutates `O_NONBLOCK` on `fds[0..2]`.

use aegis_proto::{SudoProxyRequest, SudoProxyResponse};
use std::collections::VecDeque;
use std::io::Write;
use std::os::unix::io::{AsRawFd, RawFd};
use std::os::unix::net::UnixStream;
use std::sync::Arc;
use std::time::{Duration, Instant};

use super::pty::allocate_container_pty;
use super::sudo_srv::{
    close_fds, read_wait_fd_exit_code, send_lane_b_signal, send_sudo_resp, try_reap_child,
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
    fds: [RawFd; 3],
    pre_buf: Vec<u8>,
    stream: &mut UnixStream,
) {
    let cols = if req.cols == 0 { 80 } else { req.cols.clamp(10, 1000) };
    let rows = if req.rows == 0 { 24 } else { req.rows.clamp(4, 500) };

    let (master_fd, slave_fd) = match allocate_container_pty(leader_pid, 0, 0o600, cols, rows) {
        Ok(pair) => pair,
        Err(e) => {
            close_fds(fds);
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

    // Inherit outer terminal erase character & UTF-8 input mode on inner slave
    unsafe {
        let mut outer_t: libc::termios = std::mem::zeroed();
        let mut inner_t: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fds[0], &mut outer_t) == 0 && libc::tcgetattr(slave_fd, &mut inner_t) == 0 {
            inner_t.c_cc[libc::VERASE] = outer_t.c_cc[libc::VERASE];
            if (outer_t.c_iflag & libc::IUTF8) != 0 {
                inner_t.c_iflag |= libc::IUTF8;
            }
            let _ = libc::tcsetattr(slave_fd, libc::TCSANOW, &inner_t);
        }
    }

    // Step 1 of 2-step barrier: notify client that policy passed and nested PTY is ready
    if stream.write_all(&[SUDO_PTY_ACK]).is_err() || stream.flush().is_err() {
        unsafe {
            libc::close(master_fd);
            libc::close(slave_fd);
        }
        close_fds(fds);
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
            let n = unsafe {
                libc::recv(
                    stream.as_raw_fd(),
                    tmp.as_mut_ptr() as *mut libc::c_void,
                    tmp.len(),
                    libc::MSG_DONTWAIT,
                )
            };
            if n <= 0 {
                break;
            }
            ctrl_rx.extend(&tmp[..n as usize]);
        }
    }
    if !got_client_ack {
        unsafe {
            libc::close(master_fd);
            libc::close(slave_fd);
        }
        close_fds(fds);
        return;
    }

    let spawn_res = rt.spawn_in_container(
        inst_id,
        true, // Lane B (UID 0)!
        &req.argv,
        &req.cwd,
        safe_env,
        [slave_fd, slave_fd, slave_fd],
        true, // Own controlling terminal (/dev/tty + real job control)!
    );
    unsafe {
        libc::close(slave_fd);
    }

    let handle = match spawn_res {
        Ok(h) => h,
        Err(e) => {
            unsafe {
                libc::close(master_fd);
            }
            close_fds(fds);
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
    unsafe {
        let fl = libc::fcntl(master_fd, libc::F_GETFL);
        if fl >= 0 {
            let _ = libc::fcntl(master_fd, libc::F_SETFL, fl | libc::O_NONBLOCK);
        }
    }

    let exit_code = pump_sudo_pty_child(handle, master_fd, fds[0], fds[1], stream, &mut ctrl_rx);

    unsafe {
        libc::close(master_fd);
    }
    close_fds(fds);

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
    while !buf.is_empty() {
        if buf[0] != SUDO_PTY_RESIZE_TAG {
            buf.pop_front();
            continue;
        }
        if buf.len() < 5 {
            break;
        }
        let _tag = buf.pop_front();
        let c_hi = buf.pop_front().unwrap();
        let c_lo = buf.pop_front().unwrap();
        let r_hi = buf.pop_front().unwrap();
        let r_lo = buf.pop_front().unwrap();
        let cols = u16::from_be_bytes([c_hi, c_lo]).clamp(10, 1000);
        let rows = u16::from_be_bytes([r_hi, r_lo]).clamp(4, 500);
        out.push((cols, rows));
    }
    out
}

fn apply_master_winsize(master_fd: RawFd, cols: u16, rows: u16) {
    let ws = libc::winsize {
        ws_row: rows.clamp(4, 500),
        ws_col: cols.clamp(10, 1000),
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    unsafe {
        let _ = libc::ioctl(master_fd, libc::TIOCSWINSZ as _, &ws);
    }
}

fn flush_queue_to_fd_chunked(fd: RawFd, queue: &mut VecDeque<u8>, max_chunk: usize) -> bool {
    if queue.is_empty() {
        return true;
    }
    let slice = queue.as_slices().0;
    let take = slice.len().min(max_chunk);
    if take == 0 {
        return true;
    }
    let n = unsafe { libc::write(fd, slice.as_ptr() as *const libc::c_void, take) };
    if n > 0 {
        queue.drain(..n as usize);
        true
    } else if n < 0 {
        let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
        err == libc::EINTR || err == libc::EAGAIN || err == libc::EWOULDBLOCK
    } else {
        false
    }
}

fn drain_master_output_bounded(
    master_fd: RawFd,
    master_closed: bool,
    outer_stdout: RawFd,
    to_stdout: &mut VecDeque<u8>,
) {
    let deadline = Instant::now() + Duration::from_millis(EXIT_DRAIN_BUDGET_MS);
    let mut drained = 0usize;
    let mut tmp = [0u8; 4096];

    while !master_closed && Instant::now() < deadline && drained < EXIT_DRAIN_MAX_BYTES {
        let mut pfd = libc::pollfd {
            fd: master_fd,
            events: libc::POLLIN,
            revents: 0,
        };
        let rc = unsafe { libc::poll(&mut pfd, 1, 15) };
        if rc <= 0 {
            break;
        }
        if (pfd.revents & libc::POLLIN) != 0 {
            let n = unsafe {
                libc::read(
                    master_fd,
                    tmp.as_mut_ptr() as *mut libc::c_void,
                    tmp.len().min(EXIT_DRAIN_MAX_BYTES - drained),
                )
            };
            if n > 0 {
                to_stdout.extend(&tmp[..n as usize]);
                drained += n as usize;
            } else {
                break;
            }
        } else {
            break;
        }
    }

    let flush_deadline = Instant::now() + Duration::from_millis(EXIT_DRAIN_BUDGET_MS);
    while !to_stdout.is_empty() && Instant::now() < flush_deadline {
        let mut pfd = libc::pollfd {
            fd: outer_stdout,
            events: libc::POLLOUT,
            revents: 0,
        };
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
    master_fd: RawFd,
    outer_stdin: RawFd,
    outer_stdout: RawFd,
    stream: &UnixStream,
    ctrl_rx: &mut VecDeque<u8>,
) -> i32 {
    let pid = handle.pid;
    let mut wait_fd = handle.wait_fd;
    let sfd = stream.as_raw_fd();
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
                fd: if master_closed { -1 } else { outer_stdin },
                events: if !master_closed && to_master.len() < MAX_TO_MASTER_BUF {
                    libc::POLLIN
                } else {
                    0
                },
                revents: 0,
            },
            libc::pollfd {
                fd: outer_stdout,
                events: if !to_stdout.is_empty() { libc::POLLOUT } else { 0 },
                revents: 0,
            },
            libc::pollfd {
                fd: if master_closed { -1 } else { master_fd },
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
                    let n = unsafe {
                        libc::read(
                            master_fd,
                            buf.as_mut_ptr() as *mut libc::c_void,
                            buf.len().min(MAX_TO_STDOUT_BUF.saturating_sub(to_stdout.len())),
                        )
                    };
                    if n > 0 {
                        to_stdout.extend(&buf[..n as usize]);
                    } else if n == 0 {
                        master_closed = true;
                        to_master.clear();
                    } else {
                        let err = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                        if err != libc::EINTR && err != libc::EAGAIN && err != libc::EWOULDBLOCK {
                            master_closed = true;
                            to_master.clear();
                        }
                    }
                } else if is_master_pty_hangup(pfds[2].revents) {
                    master_closed = true;
                    to_master.clear();
                }
            }

            if (pfds[1].revents & libc::POLLOUT) != 0 && !to_stdout.is_empty() {
                if !flush_queue_to_fd_chunked(outer_stdout, &mut to_stdout, STDOUT_WRITE_CHUNK) {
                    peer_closed = true;
                }
            }

            if !master_closed {
                if (pfds[0].revents & libc::POLLIN) != 0 {
                    let avail = MAX_TO_MASTER_BUF.saturating_sub(to_master.len()).min(buf.len());
                    if avail > 0 {
                        let n = unsafe {
                            libc::read(outer_stdin, buf.as_mut_ptr() as *mut libc::c_void, avail)
                        };
                        if n > 0 {
                            to_master.extend(&buf[..n as usize]);
                        } else if n == 0 {
                            peer_closed = true;
                        }
                    }
                } else if (pfds[0].revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
                    peer_closed = true;
                }

                if !master_closed && (pfds[2].revents & libc::POLLOUT) != 0 && !to_master.is_empty() {
                    if !flush_queue_to_fd_chunked(master_fd, &mut to_master, 4096) {
                        master_closed = true;
                        to_master.clear();
                    }
                }
            }

            let srev = pfds[3].revents;
            if (srev & libc::POLLIN) != 0 {
                let mut rx = [0u8; 64];
                let n = unsafe {
                    libc::recv(
                        sfd,
                        rx.as_mut_ptr() as *mut libc::c_void,
                        rx.len(),
                        libc::MSG_DONTWAIT,
                    )
                };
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
            let fg_pgid = unsafe { libc::tcgetpgrp(master_fd) };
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
