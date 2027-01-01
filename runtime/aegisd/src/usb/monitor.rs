//! Daemon-lifetime `NETLINK_KOBJECT_UEVENT` monitor in `init_net` for sub-5ms USB unplug eviction
//! and 150ms debounced rescan telemetry (`usb_generation`, `usb_eligible_count`).

use std::io;
use std::mem::{size_of, MaybeUninit};
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Weak};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use super::classify::is_valid_sysfs_id;
use super::UsbPassthroughManager;

const NETLINK_KOBJECT_UEVENT: libc::c_int = 15;
const DEBOUNCE_MS: u64 = 150;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum UeventAction { Add, Remove, Bind, Unbind, Other }

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct UeventNotice {
    pub action: UeventAction,
    pub subsystem: String,
    pub devpath: String,
    pub devname: String,
    pub devtype: String,
    pub sysfs_id: Option<String>,
}

/// Strictly authenticate kernel-originated uevents (`AF_NETLINK` && `nl_pid == 0`).
#[inline]
pub(crate) fn is_kernel_uevent_sender(nl_family: u16, nl_pid: u32) -> bool {
    nl_family == libc::AF_NETLINK as u16 && nl_pid == 0
}

/// Parse NUL-separated `NETLINK_KOBJECT_UEVENT` payload for `SUBSYSTEM=usb|tty`.
pub(crate) fn parse_uevent_packet(buf: &[u8]) -> Option<UeventNotice> {
    let mut action = UeventAction::Other;
    let (mut subsystem, mut devpath, mut devname, mut devtype) =
        (String::new(), String::new(), String::new(), String::new());
    for field in buf.split(|&b| b == 0).filter(|f| !f.is_empty()) {
        let Ok(s) = std::str::from_utf8(field) else { continue };
        if let Some(v) = s.strip_prefix("ACTION=") {
            action = match v {
                "add" => UeventAction::Add,
                "remove" => UeventAction::Remove,
                "bind" => UeventAction::Bind,
                "unbind" => UeventAction::Unbind,
                _ => UeventAction::Other,
            };
        } else if let Some(v) = s.strip_prefix("SUBSYSTEM=") { subsystem = v.to_string(); }
        else if let Some(v) = s.strip_prefix("DEVPATH=") { devpath = v.to_string(); }
        else if let Some(v) = s.strip_prefix("DEVNAME=") { devname = v.to_string(); }
        else if let Some(v) = s.strip_prefix("DEVTYPE=") { devtype = v.to_string(); }
    }
    if subsystem != "usb" && subsystem != "tty" {
        return None;
    }
    // Right-to-left scan resolves hub-attached child (`1-1.2`) rather than parent hub (`1-1`).
    let sysfs_id = devpath.rsplit('/').find(|seg| is_valid_sysfs_id(seg)).map(str::to_owned);
    Some(UeventNotice { action, subsystem, devpath, devname, devtype, sysfs_id })
}

pub(crate) struct UeventMonitor {
    stop: Arc<AtomicBool>,
    wake_fd: Arc<OwnedFd>,
    join: Option<JoinHandle<()>>,
}

impl UeventMonitor {
    pub(crate) fn start(mgr: Weak<UsbPassthroughManager>) -> Result<Self, String> {
        let nl_fd = open_uevent_socket()?;
        let wake_fd = create_eventfd()?;
        let stop = Arc::new(AtomicBool::new(false));
        let (stop_t, wake_t) = (Arc::clone(&stop), Arc::clone(&wake_fd));
        let join = thread::Builder::new()
            .name("aegis-usb-uevent".into())
            .spawn(move || run_monitor_loop(nl_fd, wake_t, stop_t, mgr))
            .map_err(|e| format!("spawn usb uevent monitor failed: {e}"))?;
        Ok(Self { stop, wake_fd, join: Some(join) })
    }

    pub(crate) fn stop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        let val: u64 = 1;
        // SAFETY: `wake_fd` is a valid owned `eventfd` and `&val` provides 8 readable bytes.
        unsafe { let _ = libc::write(self.wake_fd.as_raw_fd(), (&val as *const u64).cast::<libc::c_void>(), 8); }
        if let Some(jh) = self.join.take() {
            let _ = jh.join();
        }
    }
}

impl Drop for UeventMonitor {
    fn drop(&mut self) { self.stop(); }
}

fn open_uevent_socket() -> Result<OwnedFd, String> {
    // SAFETY: `socket` takes scalar constants only.
    let raw = unsafe {
        libc::socket(libc::AF_NETLINK, libc::SOCK_DGRAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK, NETLINK_KOBJECT_UEVENT)
    };
    if raw < 0 {
        return Err(format!("socket(NETLINK_KOBJECT_UEVENT) failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `raw >= 0` is a newly created exclusively owned socket FD.
    let fd = unsafe { OwnedFd::from_raw_fd(raw) };
    // SAFETY: `libc::sockaddr_nl` is a C POD struct where all-zeroes is valid.
    let mut sa: libc::sockaddr_nl = unsafe { MaybeUninit::zeroed().assume_init() };
    sa.nl_family = libc::AF_NETLINK as _;
    sa.nl_groups = 1;
    // SAFETY: `fd` is valid and `sa` has exact size `size_of::<sockaddr_nl>()`.
    if unsafe { libc::bind(fd.as_raw_fd(), (&sa as *const libc::sockaddr_nl).cast::<libc::sockaddr>(), size_of::<libc::sockaddr_nl>() as libc::socklen_t) } != 0 {
        return Err(format!("bind(NETLINK_KOBJECT_UEVENT) failed: {}", io::Error::last_os_error()));
    }
    Ok(fd)
}

fn create_eventfd() -> Result<Arc<OwnedFd>, String> {
    // SAFETY: `eventfd` takes scalar flags only.
    let fd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
    if fd < 0 {
        return Err(format!("eventfd failed: {}", io::Error::last_os_error()));
    }
    // SAFETY: `fd >= 0` is a newly created exclusively owned FD.
    Ok(Arc::new(unsafe { OwnedFd::from_raw_fd(fd) }))
}

fn run_monitor_loop(
    nl_fd: OwnedFd,
    wake_fd: Arc<OwnedFd>,
    stop: Arc<AtomicBool>,
    mgr_weak: Weak<UsbPassthroughManager>,
) {
    let mut buf = [0u8; 8192];
    let mut debounce_dl: Option<Instant> = None;

    while !stop.load(Ordering::Acquire) {
        let timeout_ms: libc::c_int = debounce_dl.map_or(-1, |dl| {
            dl.saturating_duration_since(Instant::now()).as_millis().min(DEBOUNCE_MS as u128) as libc::c_int
        });
        let mut pfds = [
            libc::pollfd { fd: nl_fd.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: wake_fd.as_raw_fd(), events: libc::POLLIN, revents: 0 },
        ];
        // SAFETY: `pfds` is a valid 2-element stack array referencing live FDs.
        let rc = unsafe { libc::poll(pfds.as_mut_ptr(), 2, timeout_ms) };
        if rc < 0 {
            if io::Error::last_os_error().kind() == io::ErrorKind::Interrupted { continue; }
            break;
        }
        if (pfds[1].revents & libc::POLLIN) != 0 || stop.load(Ordering::Acquire) {
            break;
        }
        if (pfds[0].revents & libc::POLLIN) != 0 {
            let Some(mgr) = mgr_weak.upgrade() else { break };
            loop {
                // SAFETY: `libc::sockaddr_nl` is a C POD struct where all-zeroes is valid.
                let mut sender: libc::sockaddr_nl = unsafe { MaybeUninit::zeroed().assume_init() };
                let mut slen = size_of::<libc::sockaddr_nl>() as libc::socklen_t;
                // SAFETY: `nl_fd` is non-blocking; `buf` and `sender` are valid writable buffers.
                let n = unsafe {
                    libc::recvfrom(
                        nl_fd.as_raw_fd(), buf.as_mut_ptr().cast::<libc::c_void>(), buf.len(), 0,
                        (&mut sender as *mut libc::sockaddr_nl).cast::<libc::sockaddr>(), &mut slen,
                    )
                };
                if n < 0 {
                    let err = io::Error::last_os_error().raw_os_error();
                    if err == Some(libc::EINTR) { continue; }
                    break;
                }
                if (slen as usize) < size_of::<libc::sockaddr_nl>()
                    || !is_kernel_uevent_sender(sender.nl_family, sender.nl_pid)
                {
                    continue;
                }
                let Some(notice) = parse_uevent_packet(&buf[..n as usize]) else { continue };
                if notice.action == UeventAction::Remove {
                    mgr.on_usb_device_removed(&notice);
                }
                if matches!(notice.action, UeventAction::Add | UeventAction::Remove | UeventAction::Bind | UeventAction::Unbind) {
                    debounce_dl = Some(Instant::now() + Duration::from_millis(DEBOUNCE_MS));
                }
            }
        }
        if debounce_dl.is_some_and(|dl| Instant::now() >= dl) {
            debounce_dl = None;
            if let Some(mgr) = mgr_weak.upgrade() { mgr.rescan_and_bump_generation(); } else { break; }
        }
    }
}
