//! `epoll` + `eventfd` + `inotify` exclusive `EVIOCGRAB` forwarding loop (`aegisd -> Xlorie .xaux/evdev.sock`).
//! Spike S1 kernel invariant: `EVIOCGKEY` flushes earlier queued ring-buffer events, so it is called
//! ONLY during pre-grab quiesce, once right after `EVIOCGRAB(1)`, and on `RCtrl+RAlt` release wait.

use aegis_proto::{AEGIS_EVDEV_RELEASE_APP, AEGIS_EVDEV_RELEASE_HOTKEY, AEGIS_EVDEV_RELEASE_UNPLUG};
use std::collections::{HashMap, HashSet};
use std::io;
use std::mem::{size_of, MaybeUninit};
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use super::classify::{
    eviocgkey, probe_evdev_fd, scan_external_devices_detailed, EVIOCGRAB, EV_KEY, EV_REL, EV_SYN,
    REL_X, REL_Y, SYN_REPORT,
};
use super::{
    encode_evdev_btn, encode_evdev_key, encode_evdev_rel, encode_evdev_release_all,
    encode_evdev_scroll, map_evdev_button, map_evdev_key, map_evdev_wheel, GrabConfig,
    GrabStatusInner, HotkeyTracker,
};
use crate::sys::{lock_or_recover, open_cloexec, to_cstr};

const QUIESCE_TIMEOUT_MS: u64 = 500;
const QUIESCE_POLL_MS: u64 = 10;
const HOTKEY_RELEASE_WAIT_MS: u64 = 300;
const HOTPLUG_DEBOUNCE_MS: u64 = 100;
const SOCK_WRITE_TIMEOUT_MS: u64 = 250;
const TOK_WAKE: u64 = 1;
const TOK_SOCK: u64 = 2;
const TOK_INOTIFY: u64 = 3;
const TOK_DEV_BASE: u64 = 100;

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct InputEvent { tv_sec: libc::c_long, tv_usec: libc::c_long, type_: u16, code: u16, value: i32 }
#[cfg(target_pointer_width = "64")]
const _: () = assert!(size_of::<InputEvent>() == 24);

pub(crate) struct GrabbedDevice {
    pub path: String,
    pub fd: OwnedFd,
    pub is_keyboard: bool,
    pub is_mouse: bool,
    pub has_hires_v: bool,
    pub has_hires_h: bool,
    pending_dx: i32,
    pending_dy: i32,
    held_keys: HashSet<u16>,
    held_buttons: HashSet<u8>,
}
impl Drop for GrabbedDevice {
    fn drop(&mut self) { let _ = evdev_set_grab(self.fd.as_raw_fd(), false); }
}

fn evdev_any_key_pressed(fd: RawFd) -> io::Result<bool> {
    let mut bits = [0u8; 96];
    // SAFETY: `fd` is an open evdev FD and `bits` provides 96 writable bytes (`KEY_CNT/8`).
    let rc = unsafe { libc::ioctl(fd, eviocgkey(bits.len()) as libc::Ioctl, bits.as_mut_ptr()) };
    if rc < 0 { Err(io::Error::last_os_error()) } else { Ok(bits.iter().any(|&b| b != 0)) }
}

fn evdev_set_grab(fd: RawFd, grab: bool) -> io::Result<()> {
    let arg: libc::c_ulong = if grab { 1 } else { 0 };
    // SAFETY: `fd` is an open evdev FD; Linux `evdev.c` interprets `EVIOCGRAB`'s arg as scalar bool.
    let rc = unsafe { libc::ioctl(fd, EVIOCGRAB as libc::Ioctl, arg) };
    if rc < 0 { Err(io::Error::last_os_error()) } else { Ok(()) }
}

#[inline]
fn is_cancelled(stop: &AtomicBool, cancel_epoch: &AtomicU64, my_epoch: u64) -> bool {
    stop.load(Ordering::Acquire) || cancel_epoch.load(Ordering::Acquire) != my_epoch
}

fn wait_quiesce(fd: RawFd, stop: &AtomicBool, cancel_epoch: &AtomicU64, my_epoch: u64) {
    let deadline = Instant::now() + Duration::from_millis(QUIESCE_TIMEOUT_MS);
    while matches!(evdev_any_key_pressed(fd), Ok(true))
        && !is_cancelled(stop, cancel_epoch, my_epoch)
        && Instant::now() < deadline
    {
        thread::sleep(Duration::from_millis(QUIESCE_POLL_MS));
    }
}

pub(crate) fn open_quiesce_and_grab(
    path: &str, want_kb: bool, want_mouse: bool,
    stop: &AtomicBool, cancel_epoch: &AtomicU64, my_epoch: u64,
) -> Result<Option<GrabbedDevice>, String> {
    let cpath = to_cstr(path, "evdev path")?;
    let fd = open_cloexec(&cpath, libc::O_RDONLY | libc::O_NONBLOCK | libc::O_NOFOLLOW, 0)
        .map_err(|e| format!("open {path} failed: {e}"))?;
    let Some(scanned) = probe_evdev_fd(fd.as_raw_fd(), path.to_string(), false) else { return Ok(None); };
    let (is_kb, is_mouse) = (scanned.device.is_keyboard, scanned.device.is_mouse);
    if !((want_kb && is_kb) || (want_mouse && is_mouse)) { return Ok(None); }

    wait_quiesce(fd.as_raw_fd(), stop, cancel_epoch, my_epoch);
    if is_cancelled(stop, cancel_epoch, my_epoch) { return Ok(None); }
    evdev_set_grab(fd.as_raw_fd(), true).map_err(|e| format!("EVIOCGRAB(1) on {path} failed: {e}"))?;

    // Single post-grab race check: if a key landed mid-grab, ungrab -> quiesce -> re-grab once.
    if matches!(evdev_any_key_pressed(fd.as_raw_fd()), Ok(true)) {
        let _ = evdev_set_grab(fd.as_raw_fd(), false);
        wait_quiesce(fd.as_raw_fd(), stop, cancel_epoch, my_epoch);
        if is_cancelled(stop, cancel_epoch, my_epoch) { return Ok(None); }
        evdev_set_grab(fd.as_raw_fd(), true).map_err(|e| format!("EVIOCGRAB(1) retry on {path} failed: {e}"))?;
    }
    Ok(Some(GrabbedDevice {
        path: path.to_string(), fd, is_keyboard: is_kb, is_mouse,
        has_hires_v: scanned.has_hires_v, has_hires_h: scanned.has_hires_h,
        pending_dx: 0, pending_dy: 0, held_keys: HashSet::new(), held_buttons: HashSet::new(),
    }))
}

pub(crate) fn connect_evdev_sock(sock_path: &str) -> Result<UnixStream, String> {
    let sock = UnixStream::connect(sock_path).map_err(|e| format!("connect {sock_path} failed: {e}"))?;
    let _ = sock.set_write_timeout(Some(Duration::from_millis(SOCK_WRITE_TIMEOUT_MS)));
    Ok(sock)
}

pub(crate) fn create_eventfd() -> Result<Arc<OwnedFd>, String> {
    // SAFETY: `eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC)` takes scalar arguments only.
    let fd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
    if fd < 0 { return Err(format!("eventfd failed: {}", io::Error::last_os_error())); }
    // SAFETY: `eventfd` succeeded and returned a newly created owned FD.
    Ok(Arc::new(unsafe { OwnedFd::from_raw_fd(fd) }))
}

pub(crate) fn signal_eventfd(fd: &OwnedFd) {
    let val: u64 = 1;
    // SAFETY: `fd` is a live `OwnedFd` wrapping an `eventfd` and `&val` is 8 readable bytes.
    let _ = unsafe { libc::write(fd.as_raw_fd(), (&val as *const u64).cast::<libc::c_void>(), 8) };
}

fn send_all_nosig(sock_fd: RawFd, mut data: &[u8]) -> io::Result<()> {
    while !data.is_empty() {
        // SAFETY: `sock_fd` is a connected stream socket and `data` provides `data.len()` bytes.
        let n = unsafe { libc::send(sock_fd, data.as_ptr().cast::<libc::c_void>(), data.len(), libc::MSG_NOSIGNAL) };
        if n < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted { continue; }
            return Err(err);
        }
        if n == 0 { return Err(io::Error::from(io::ErrorKind::WriteZero)); }
        data = &data[n as usize..];
    }
    Ok(())
}

fn epoll_add(ep: RawFd, fd: RawFd, events: u32, token: u64) -> io::Result<()> {
    let mut ev = libc::epoll_event { events, u64: token };
    // SAFETY: `ep` is an open epoll FD and `&mut ev` points to a valid `epoll_event`.
    if unsafe { libc::epoll_ctl(ep, libc::EPOLL_CTL_ADD, fd, &mut ev) } < 0 { Err(io::Error::last_os_error()) } else { Ok(()) }
}

fn epoll_del(ep: RawFd, fd: RawFd) {
    // SAFETY: `ep` is an open epoll FD; kernel ignores event pointer on `EPOLL_CTL_DEL`.
    let _ = unsafe { libc::epoll_ctl(ep, libc::EPOLL_CTL_DEL, fd, std::ptr::null_mut()) };
}

fn create_input_inotify() -> Option<OwnedFd> {
    // SAFETY: `inotify_init1` takes scalar flags only.
    let fd = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
    if fd < 0 { return None; }
    // SAFETY: `inotify_init1` succeeded and returned a newly created owned FD.
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };
    // SAFETY: `owned` is an open inotify FD and `c"/dev/input"` is NUL-terminated.
    let wd = unsafe { libc::inotify_add_watch(owned.as_raw_fd(), c"/dev/input".as_ptr(), libc::IN_CREATE | libc::IN_DELETE) };
    (wd >= 0).then_some(owned)
}

fn sync_status(status: &Mutex<GrabStatusInner>, devices: &HashMap<u64, GrabbedDevice>, cfg: &GrabConfig) {
    let mut st = lock_or_recover(status);
    st.grabbed_paths = devices.values().map(|d| d.path.clone()).collect();
    st.grabbed_keyboard = cfg.grab_keyboard && devices.values().any(|d| d.is_keyboard);
    st.grabbed_mouse = cfg.grab_mouse && devices.values().any(|d| d.is_mouse);
}

fn clear_status_inactive(status: &Mutex<GrabStatusInner>, released_by_hotkey: bool) {
    let mut st = lock_or_recover(status);
    if st.active || released_by_hotkey { st.grab_epoch = st.grab_epoch.saturating_add(1); }
    st.active = false; st.instance_id = None; st.evdev_sock_path = None;
    st.grabbed_paths.clear(); st.grabbed_keyboard = false; st.grabbed_mouse = false;
    st.released_by_hotkey = released_by_hotkey;
}

enum ReadOutcome { Ok, HotkeyTriggered, DeviceGone, SockError }

fn flush_rel(dev: &mut GrabbedDevice, sock_fd: RawFd) -> io::Result<()> {
    if dev.pending_dx != 0 || dev.pending_dy != 0 {
        let pkt = encode_evdev_rel(dev.pending_dx, dev.pending_dy);
        dev.pending_dx = 0; dev.pending_dy = 0;
        send_all_nosig(sock_fd, &pkt)?;
    }
    Ok(())
}

fn drain_device(dev: &mut GrabbedDevice, cfg: &GrabConfig, sock_fd: RawFd, hotkey: &mut HotkeyTracker) -> ReadOutcome {
    let mut events = [InputEvent::default(); 64];
    let buf_bytes = size_of::<InputEvent>() * events.len();
    loop {
        // SAFETY: `dev.fd` is non-blocking evdev FD; `events` has `buf_bytes` aligned writable bytes.
        let n = unsafe { libc::read(dev.fd.as_raw_fd(), events.as_mut_ptr().cast::<libc::c_void>(), buf_bytes) };
        if n < 0 {
            return match io::Error::last_os_error().raw_os_error() {
                Some(libc::EAGAIN) => ReadOutcome::Ok,
                Some(libc::EINTR) => continue,
                _ => ReadOutcome::DeviceGone,
            };
        }
        if n == 0 { return ReadOutcome::DeviceGone; }
        for ev in &events[..(n as usize) / size_of::<InputEvent>()] {
            match ev.type_ {
                EV_REL if cfg.grab_mouse && dev.is_mouse => match ev.code {
                    REL_X => dev.pending_dx = dev.pending_dx.saturating_add(ev.value),
                    REL_Y => dev.pending_dy = dev.pending_dy.saturating_add(ev.value),
                    _ => if let Some((dx, dy)) = map_evdev_wheel(ev.code, ev.value, dev.has_hires_v, dev.has_hires_h) {
                        if (dx != 0 || dy != 0) && send_all_nosig(sock_fd, &encode_evdev_scroll(dx, dy)).is_err() {
                            return ReadOutcome::SockError;
                        }
                    },
                },
                EV_KEY => if let Some(btn) = map_evdev_button(ev.code) {
                    if cfg.grab_mouse && dev.is_mouse && (ev.value == 0 || ev.value == 1) {
                        if flush_rel(dev, sock_fd).is_err() { return ReadOutcome::SockError; }
                        let pressed = ev.value == 1;
                        if pressed { dev.held_buttons.insert(btn); } else { dev.held_buttons.remove(&btn); }
                        if send_all_nosig(sock_fd, &encode_evdev_btn(btn, pressed)).is_err() { return ReadOutcome::SockError; }
                    }
                } else if cfg.grab_keyboard && dev.is_keyboard {
                    if let Some((code, pressed)) = map_evdev_key(ev.code, ev.value) {
                        if hotkey.on_key(code, pressed) { return ReadOutcome::HotkeyTriggered; }
                        if pressed { dev.held_keys.insert(code); } else { dev.held_keys.remove(&code); }
                        if send_all_nosig(sock_fd, &encode_evdev_key(code, pressed)).is_err() { return ReadOutcome::SockError; }
                    }
                },
                EV_SYN if ev.code == SYN_REPORT => if flush_rel(dev, sock_fd).is_err() { return ReadOutcome::SockError; },
                _ => {}
            }
        }
    }
}

fn release_unplugged(u: &GrabbedDevice, rem: &HashMap<u64, GrabbedDevice>, sock_fd: RawFd, hk: &mut HotkeyTracker) -> io::Result<()> {
    for &c in &u.held_keys {
        if !rem.values().any(|d| d.held_keys.contains(&c)) {
            let _ = hk.on_key(c, false);
            send_all_nosig(sock_fd, &encode_evdev_key(c, false))?;
        }
    }
    for &b in &u.held_buttons {
        if !rem.values().any(|d| d.held_buttons.contains(&b)) {
            send_all_nosig(sock_fd, &encode_evdev_btn(b, false))?;
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn run_grab_worker(
    cfg: GrabConfig, sock: UnixStream, initial_devices: Vec<GrabbedDevice>,
    wake_fd: Arc<OwnedFd>, stop: Arc<AtomicBool>, cancel_epoch: Arc<AtomicU64>, my_epoch: u64,
    status: Arc<Mutex<GrabStatusInner>>, done: Arc<(Mutex<bool>, Condvar)>,
) {
    let mut devices: HashMap<u64, GrabbedDevice> = HashMap::new();
    let (mut next_tok, sock_fd) = (TOK_DEV_BASE, sock.as_raw_fd());

    // SAFETY: `epoll_create1(EPOLL_CLOEXEC)` takes scalar flags only.
    let ep_raw = unsafe { libc::epoll_create1(libc::EPOLL_CLOEXEC) };
    if ep_raw < 0 {
        drop(initial_devices);
        clear_status_inactive(&status, false);
        *lock_or_recover(&done.0) = true;
        done.1.notify_all();
        return;
    }
    // SAFETY: `epoll_create1` succeeded and returned a newly created owned FD.
    let ep = unsafe { OwnedFd::from_raw_fd(ep_raw) };
    let ep_fd = ep.as_raw_fd();
    let _ = epoll_add(ep_fd, wake_fd.as_raw_fd(), libc::EPOLLIN as u32, TOK_WAKE);
    let _ = epoll_add(ep_fd, sock_fd, (libc::EPOLLIN | libc::EPOLLRDHUP) as u32, TOK_SOCK);
    let inotify_fd = create_input_inotify();
    if let Some(ref ifd) = inotify_fd { let _ = epoll_add(ep_fd, ifd.as_raw_fd(), libc::EPOLLIN as u32, TOK_INOTIFY); }
    for dev in initial_devices {
        let tok = next_tok; next_tok += 1;
        if epoll_add(ep_fd, dev.fd.as_raw_fd(), libc::EPOLLIN as u32, tok).is_ok() { devices.insert(tok, dev); }
    }
    sync_status(&status, &devices, &cfg);

    let (mut hotkey, mut hotplug_dl) = (HotkeyTracker::default(), None::<Instant>);
    let mut ev_buf = [MaybeUninit::<libc::epoll_event>::zeroed(); 32];
    let (mut exit_reason, mut hotkey_exit) = (None::<u8>, false);

    'main: while !is_cancelled(&stop, &cancel_epoch, my_epoch) {
        if devices.is_empty() { exit_reason = Some(AEGIS_EVDEV_RELEASE_UNPLUG); break; }
        let timeout_ms: libc::c_int = hotplug_dl.map_or(-1, |dl| {
            dl.saturating_duration_since(Instant::now()).as_millis().min(HOTPLUG_DEBOUNCE_MS as u128) as libc::c_int
        });
        // SAFETY: `ep_fd` is open and `ev_buf` holds 32 writable `epoll_event` slots.
        let n = unsafe { libc::epoll_wait(ep_fd, ev_buf.as_mut_ptr().cast::<libc::epoll_event>(), ev_buf.len() as libc::c_int, timeout_ms) };
        if n < 0 { if io::Error::last_os_error().kind() == io::ErrorKind::Interrupted { continue; } else { break; } }

        for slot in &ev_buf[..n as usize] {
            // SAFETY: `epoll_wait` initialized slots `0..n`.
            let ev = unsafe { slot.assume_init() };
            match ev.u64 {
                TOK_WAKE => {
                    let mut val = 0u64;
                    // SAFETY: `wake_fd` is a non-blocking eventfd and `&mut val` is 8 bytes.
                    let _ = unsafe { libc::read(wake_fd.as_raw_fd(), (&mut val as *mut u64).cast::<libc::c_void>(), 8) };
                    if is_cancelled(&stop, &cancel_epoch, my_epoch) { exit_reason = Some(AEGIS_EVDEV_RELEASE_APP); break 'main; }
                }
                TOK_SOCK => break 'main,
                TOK_INOTIFY => if let Some(ref ifd) = inotify_fd {
                    let mut discard = [0u8; 4096];
                    // SAFETY: `ifd` is non-blocking inotify FD and `discard` is 4096 bytes.
                    while unsafe { libc::read(ifd.as_raw_fd(), discard.as_mut_ptr().cast::<libc::c_void>(), discard.len()) } > 0 {}
                    hotplug_dl = Some(Instant::now() + Duration::from_millis(HOTPLUG_DEBOUNCE_MS));
                },
                tok => {
                    let mut gone = false;
                    if let Some(dev) = devices.get_mut(&tok) {
                        if (ev.events & (libc::EPOLLERR | libc::EPOLLHUP) as u32) != 0 { gone = true; }
                        else { match drain_device(dev, &cfg, sock_fd, &mut hotkey) {
                            ReadOutcome::Ok => {}
                            ReadOutcome::DeviceGone => gone = true,
                            ReadOutcome::SockError => break 'main,
                            ReadOutcome::HotkeyTriggered => { hotkey_exit = true; exit_reason = Some(AEGIS_EVDEV_RELEASE_HOTKEY); break 'main; }
                        }}
                    }
                    if gone {
                        if let Some(rem) = devices.remove(&tok) {
                            epoll_del(ep_fd, rem.fd.as_raw_fd());
                            if release_unplugged(&rem, &devices, sock_fd, &mut hotkey).is_err() { break 'main; }
                            sync_status(&status, &devices, &cfg);
                        }
                        if devices.is_empty() { exit_reason = Some(AEGIS_EVDEV_RELEASE_UNPLUG); break 'main; }
                    }
                }
            }
        }

        if hotplug_dl.is_some_and(|dl| Instant::now() >= dl) && !is_cancelled(&stop, &cancel_epoch, my_epoch) {
            hotplug_dl = None;
            let active: HashSet<String> = devices.values().map(|d| d.path.clone()).collect();
            let mut changed = false;
            for s in scan_external_devices_detailed(&active) {
                if active.contains(&s.device.path) || cfg.device_filter.as_ref().is_some_and(|f| !f.contains(&s.device.path)) { continue; }
                if let Ok(Some(dev)) = open_quiesce_and_grab(&s.device.path, cfg.grab_keyboard, cfg.grab_mouse, &stop, &cancel_epoch, my_epoch) {
                    let tok = next_tok; next_tok += 1;
                    if epoll_add(ep_fd, dev.fd.as_raw_fd(), libc::EPOLLIN as u32, tok).is_ok() { devices.insert(tok, dev); changed = true; }
                }
            }
            if changed { sync_status(&status, &devices, &cfg); }
        }
    }

    if is_cancelled(&stop, &cancel_epoch, my_epoch) && exit_reason.is_none() { exit_reason = Some(AEGIS_EVDEV_RELEASE_APP); }
    if let Some(reason) = exit_reason { let _ = send_all_nosig(sock_fd, &encode_evdev_release_all(reason)); }
    if hotkey_exit {
        clear_status_inactive(&status, true);
        let dl = Instant::now() + Duration::from_millis(HOTKEY_RELEASE_WAIT_MS);
        while Instant::now() < dl && !stop.load(Ordering::Acquire)
            && devices.values().any(|d| matches!(evdev_any_key_pressed(d.fd.as_raw_fd()), Ok(true)))
        {
            thread::sleep(Duration::from_millis(QUIESCE_POLL_MS));
        }
    } else {
        clear_status_inactive(&status, false);
    }
    devices.clear(); // Drop invokes EVIOCGRAB(0) + close on every FD.
    drop(sock);
    *lock_or_recover(&done.0) = true;
    done.1.notify_all();
}
