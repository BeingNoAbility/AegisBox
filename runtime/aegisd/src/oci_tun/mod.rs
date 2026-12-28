//! Pure-Rust `smoltcp` Transparent `aegis0` TUN Engine inside Private `CLONE_NEWNET`.
//!
//! Architecture & Security Invariants:
//! 1. **Zero `iptables`, zero `pasta`/`passt`, zero `USER_NS`, zero loopback UDP sockets**:
//!    `aegis0` (`10.88.0.2/24`, gw `10.88.0.1`, MTU 1500) lives strictly inside the container/Pod's
//!    private `CLONE_NEWNET` and is destroyed automatically by the kernel when `tun_fd` closes.
//! 2. **App-UID `VpnService` Transparency**: every outbound TCP & UDP session connects inward to
//!    the unprivileged Android App's `0700` `AF_UNIX` `net_relay.sock` (mode `0600`, `SO_PEERCRED == app_uid`,
//!    mutual 256-bit Keystore token auth), so `netd` routes traffic seamlessly through Android's
//!    active network / `VpnService` (`uidrange 10xxx`).
//! 3. **Bounded Memory, Sockets & Zero Idle Wakeups**:
//!    - Max 64 concurrent `smoltcp` TCP sockets (32 KiB RX + 32 KiB TX each -> <= 4 MiB worst-case).
//!    - Max 64 concurrent UDP NAT sessions (60s LRU eviction).
//!    - `poll(..., -1)` sleeps at 0% CPU whenever no tunnel or UDP session is active.
//! 4. **Authentic `ECONNREFUSED` on Anti-SSRF / Refusal**:
//!    Initial TCP SYN packets are held until App confirms `0x00 OK`; if App rejects (anti-SSRF /
//!    quota / connect error), we synthesize a valid IPv4 TCP `RST+ACK` back into `aegis0`.

mod engine;
mod packet;
mod tun_if;
#[cfg(test)]
mod tests;

pub use tun_if::create_netns_tun_aegis0;

use std::fs::File;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};

use crate::unix_util::{zeroize_string, WakePipe};

pub const TUN_GUEST_IP: [u8; 4] = [10, 88, 0, 2];
pub const TUN_GW_IP: [u8; 4] = [10, 88, 0, 1];
pub const TUN_MTU: usize = 1500;

pub const RELAY_OP_TCP_OPEN: u8 = 0x01;
pub const RELAY_OP_UDP_SESSION: u8 = 0x02;
pub const RELAY_STATUS_OK: u8 = 0x00;
pub const RELAY_STATUS_SSRF_BLOCKED: u8 = 0x01;
pub const RELAY_STATUS_QUOTA_EXCEEDED: u8 = 0x02;
pub const RELAY_STATUS_CONNECT_ERR: u8 = 0x03;

pub(super) const RELAY_HANDSHAKE_TIMEOUT_SECS: u64 = 10;

#[derive(Clone)]
pub struct NetRelayConfig {
    pub sock_path: String,
    pub token: String,
    pub expected_app_uid: u32,
}

impl Drop for NetRelayConfig {
    fn drop(&mut self) {
        zeroize_string(&mut self.token);
    }
}

pub struct OciTunEngine {
    stop: Arc<AtomicBool>,
    wake_wr: Mutex<Option<File>>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl OciTunEngine {
    pub fn start(
        inst_id: u32,
        tun_file: File,
        relay_cfg: Arc<Mutex<Option<NetRelayConfig>>>,
    ) -> Result<Self, String> {
        let (stop_rd, stop_wr) = WakePipe::new()?.into_parts();
        let (evt_rd, evt_wr_file) = WakePipe::new()?.into_parts();
        let evt_wr = Arc::new(Mutex::new(evt_wr_file));

        let stop = Arc::new(AtomicBool::new(false));
        let stop_bg = Arc::clone(&stop);

        let handle = thread::Builder::new()
            .name(format!("oci-tun-{inst_id}"))
            .spawn(move || {
                engine::run_tun_event_loop(
                    inst_id,
                    tun_file,
                    stop_rd,
                    evt_rd,
                    evt_wr,
                    relay_cfg,
                    stop_bg,
                );
            })
            .map_err(|e| format!("spawn oci-tun thread failed: {e}"))?;

        Ok(Self {
            stop,
            wake_wr: Mutex::new(Some(stop_wr)),
            thread: Mutex::new(Some(handle)),
        })
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Ok(mut guard) = self.wake_wr.lock() {
            WakePipe::signal_and_close(&mut guard);
        }
        if let Ok(mut guard) = self.thread.lock() {
            if let Some(h) = guard.take() {
                let _ = h.join();
            }
        }
    }
}

impl Drop for OciTunEngine {
    fn drop(&mut self) {
        self.stop();
    }
}
