//! P0 External Keyboard & Mouse Exclusive Capture (`EVIOCGRAB -> Xlorie .xaux/evdev.sock`).
//! Pure translation helpers + `ExternalInputManager` lifecycle & urgent release guarantees.

pub(crate) mod classify;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) mod grab_loop;
#[cfg(test)]
mod tests;

use aegis_proto::{
    ExternalInputStatus, AEGIS_EVDEV_BTN, AEGIS_EVDEV_KEY, AEGIS_EVDEV_REL,
    AEGIS_EVDEV_RELEASE_ALL, AEGIS_EVDEV_SCROLL,
};
use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use self::classify::{
    scan_external_devices, BTN_EXTRA, BTN_FORWARD, BTN_LEFT, BTN_MIDDLE, BTN_RIGHT, BTN_SIDE,
    KEY_RIGHTALT, KEY_RIGHTCTRL, REL_HWHEEL, REL_HWHEEL_HI_RES, REL_WHEEL, REL_WHEEL_HI_RES,
};
use crate::sys::{lock_or_recover, wait_timeout_or_recover};

const URGENT_RELEASE_WAIT_MS: u64 = 100;

/// Translate evdev key `(code, value)` -> `Some((code, pressed))`; drops repeat (`2`) & out-of-range.
pub(crate) fn map_evdev_key(code: u16, value: i32) -> Option<(u16, bool)> {
    if !(1..=247).contains(&code) { return None; }
    match value { 0 => Some((code, false)), 1 => Some((code, true)), _ => None }
}

/// Map Linux evdev mouse button code to X11 button number (`1,2,3,8,9,10`; never `4..=7`).
pub(crate) fn map_evdev_button(code: u16) -> Option<u8> {
    match code {
        BTN_LEFT => Some(1), BTN_MIDDLE => Some(2), BTN_RIGHT => Some(3),
        BTN_SIDE => Some(8), BTN_EXTRA => Some(9), BTN_FORWARD => Some(10),
        _ => None,
    }
}

/// Translate evdev wheel events to XI2 smooth-scroll (`1000 == 1.0` notch), suppressing low-res when hi-res exists.
pub(crate) fn map_evdev_wheel(code: u16, value: i32, has_hires_v: bool, has_hires_h: bool) -> Option<(i32, i32)> {
    match code {
        REL_WHEEL_HI_RES => Some((0, value.saturating_neg().saturating_mul(1000) / 120)),
        REL_WHEEL => (!has_hires_v).then_some((0, value.saturating_neg().saturating_mul(1000))),
        REL_HWHEEL_HI_RES => Some((value.saturating_mul(1000) / 120, 0)),
        REL_HWHEEL => (!has_hires_h).then_some((value.saturating_mul(1000), 0)),
        _ => None,
    }
}

/// Order-independent `RightCtrl + RightAlt` escape-hotkey state tracker.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub(crate) struct HotkeyTracker { rctrl: bool, ralt: bool }

impl HotkeyTracker {
    pub(crate) fn on_key(&mut self, code: u16, pressed: bool) -> bool {
        match code {
            KEY_RIGHTCTRL => self.rctrl = pressed,
            KEY_RIGHTALT => self.ralt = pressed,
            _ => return false,
        }
        pressed && self.rctrl && self.ralt
    }
}

fn encode_pkt_4(msg_type: u32, payload: [u8; 4]) -> [u8; 12] {
    let mut b = [0u8; 12];
    b[0..4].copy_from_slice(&msg_type.to_le_bytes());
    b[4..8].copy_from_slice(&4u32.to_le_bytes());
    b[8..12].copy_from_slice(&payload);
    b
}

fn encode_pkt_8(msg_type: u32, a: i32, c: i32) -> [u8; 16] {
    let mut b = [0u8; 16];
    b[0..4].copy_from_slice(&msg_type.to_le_bytes());
    b[4..8].copy_from_slice(&8u32.to_le_bytes());
    b[8..12].copy_from_slice(&a.to_le_bytes());
    b[12..16].copy_from_slice(&c.to_le_bytes());
    b
}

pub(crate) fn encode_evdev_key(code: u16, pressed: bool) -> [u8; 12] {
    let c = code.to_le_bytes();
    encode_pkt_4(AEGIS_EVDEV_KEY, [c[0], c[1], u8::from(pressed), 0])
}
pub(crate) fn encode_evdev_rel(dx: i32, dy: i32) -> [u8; 16] { encode_pkt_8(AEGIS_EVDEV_REL, dx, dy) }
pub(crate) fn encode_evdev_btn(button: u8, pressed: bool) -> [u8; 12] {
    encode_pkt_4(AEGIS_EVDEV_BTN, [button, u8::from(pressed), 0, 0])
}
pub(crate) fn encode_evdev_scroll(dx_1000: i32, dy_1000: i32) -> [u8; 16] {
    encode_pkt_8(AEGIS_EVDEV_SCROLL, dx_1000, dy_1000)
}
pub(crate) fn encode_evdev_release_all(reason: u8) -> [u8; 12] {
    encode_pkt_4(AEGIS_EVDEV_RELEASE_ALL, [reason, 0, 0, 0])
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct GrabConfig {
    pub instance_id: u32,
    pub evdev_sock_path: String,
    pub grab_keyboard: bool,
    pub grab_mouse: bool,
    pub device_filter: Option<HashSet<String>>,
}

#[derive(Default)]
pub(crate) struct GrabStatusInner {
    pub active: bool,
    pub instance_id: Option<u32>,
    pub evdev_sock_path: Option<String>,
    pub grabbed_paths: HashSet<String>,
    pub grabbed_keyboard: bool,
    pub grabbed_mouse: bool,
    pub grab_epoch: u64,
    pub released_by_hotkey: bool,
}

struct ActiveWorker {
    cfg: GrabConfig,
    stop: Arc<AtomicBool>,
    done: Arc<(Mutex<bool>, Condvar)>,
    #[cfg(any(target_os = "linux", target_os = "android"))]
    wake_fd: Arc<std::os::unix::io::OwnedFd>,
    join: Option<thread::JoinHandle<()>>,
}

pub struct ExternalInputManager {
    op_lock: Mutex<()>,
    cancel_epoch: Arc<AtomicU64>,
    worker: Mutex<Option<ActiveWorker>>,
    status: Arc<Mutex<GrabStatusInner>>,
}

impl Default for ExternalInputManager {
    fn default() -> Self { Self::new() }
}

impl ExternalInputManager {
    pub fn new() -> Self {
        Self {
            op_lock: Mutex::new(()),
            cancel_epoch: Arc::new(AtomicU64::new(0)),
            worker: Mutex::new(None),
            status: Arc::new(Mutex::new(GrabStatusInner::default())),
        }
    }

    pub fn list_status(&self) -> ExternalInputStatus {
        let (active, instance_id, paths, kb, mouse, epoch, hk) = {
            let st = lock_or_recover(&self.status);
            (st.active, st.instance_id, st.grabbed_paths.clone(), st.grabbed_keyboard, st.grabbed_mouse, st.grab_epoch, st.released_by_hotkey)
        };
        let devices = scan_external_devices(&paths);
        ExternalInputStatus {
            active, instance_id, grabbed_count: paths.len(),
            grabbed_keyboard: kb, grabbed_mouse: mouse, grab_epoch: epoch, released_by_hotkey: hk, devices,
        }
    }

    fn stop_active_worker_locked(&self) {
        if let Some(mut w) = lock_or_recover(&self.worker).take() {
            w.stop.store(true, Ordering::SeqCst);
            #[cfg(any(target_os = "linux", target_os = "android"))]
            grab_loop::signal_eventfd(&w.wake_fd);

            let deadline = Instant::now() + Duration::from_millis(URGENT_RELEASE_WAIT_MS);
            let mut g = lock_or_recover(&w.done.0);
            while !*g {
                let rem = deadline.saturating_duration_since(Instant::now());
                if rem.is_zero() { break; }
                g = wait_timeout_or_recover(&w.done.1, g, rem).0;
            }
            let finished = *g;
            drop(g);
            if finished { if let Some(jh) = w.join.take() { let _ = jh.join(); } }
        }
        let mut st = lock_or_recover(&self.status);
        if st.active { st.grab_epoch = st.grab_epoch.saturating_add(1); }
        st.active = false; st.instance_id = None; st.evdev_sock_path = None;
        st.grabbed_paths.clear(); st.grabbed_keyboard = false; st.grabbed_mouse = false;
        st.released_by_hotkey = false;
    }

    /// Immediately abort any in-flight grab and drop all active `EVIOCGRAB` leases (`<= 100ms`).
    pub fn release_all_urgent(&self) {
        self.cancel_epoch.fetch_add(1, Ordering::SeqCst);
        if let Some(ref w) = *lock_or_recover(&self.worker) {
            w.stop.store(true, Ordering::SeqCst);
            #[cfg(any(target_os = "linux", target_os = "android"))]
            grab_loop::signal_eventfd(&w.wake_fd);
        }
        let _op = lock_or_recover(&self.op_lock);
        self.stop_active_worker_locked();
    }

    /// Release active grab only if it currently targets `instance_id`.
    pub fn release_if_instance(&self, instance_id: u32) {
        let matches = lock_or_recover(&self.status).instance_id == Some(instance_id)
            || lock_or_recover(&self.worker).as_ref().is_some_and(|w| w.cfg.instance_id == instance_id);
        if matches { self.release_all_urgent(); }
    }

    /// Idempotently acquire or release exclusive external keyboard/mouse capture.
    pub fn set_grab(
        &self, instance_id: u32, evdev_sock_path: &str, enabled: bool,
        grab_keyboard: bool, grab_mouse: bool, device_paths: Option<Vec<String>>,
    ) -> Result<ExternalInputStatus, String> {
        if !enabled || (!grab_keyboard && !grab_mouse) {
            self.release_all_urgent();
            return Ok(self.list_status());
        }
        let _op = lock_or_recover(&self.op_lock);
        let new_cfg = GrabConfig {
            instance_id, evdev_sock_path: evdev_sock_path.to_string(), grab_keyboard, grab_mouse,
            device_filter: device_paths.map(|v| v.into_iter().collect()),
        };
        {
            let wg = lock_or_recover(&self.worker);
            if let Some(ref w) = *wg {
                if !*lock_or_recover(&w.done.0) && w.cfg == new_cfg && lock_or_recover(&self.status).active {
                    drop(wg);
                    return Ok(self.list_status());
                }
            }
        }
        self.stop_active_worker_locked();
        let my_epoch = self.cancel_epoch.load(Ordering::Acquire);
        self.start_grab_session_locked(new_cfg, my_epoch)
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    fn start_grab_session_locked(&self, cfg: GrabConfig, my_epoch: u64) -> Result<ExternalInputStatus, String> {
        let candidates: Vec<String> = self::classify::scan_external_devices_detailed(&HashSet::new())
            .into_iter()
            .filter(|s| (cfg.grab_keyboard && s.device.is_keyboard) || (cfg.grab_mouse && s.device.is_mouse))
            .filter(|s| cfg.device_filter.as_ref().is_none_or(|f| f.contains(&s.device.path)))
            .map(|s| s.device.path)
            .collect();
        if candidates.is_empty() { return Ok(self.list_status()); }

        let sock = grab_loop::connect_evdev_sock(&cfg.evdev_sock_path)?;
        let wake_fd = grab_loop::create_eventfd()?;
        let stop = Arc::new(AtomicBool::new(false));
        let done = Arc::new((Mutex::new(false), Condvar::new()));
        let (mut grabbed, mut last_err) = (Vec::<grab_loop::GrabbedDevice>::new(), None::<String>);
        for path in &candidates {
            if self.cancel_epoch.load(Ordering::Acquire) != my_epoch { return Ok(self.list_status()); }
            match grab_loop::open_quiesce_and_grab(path, cfg.grab_keyboard, cfg.grab_mouse, &stop, &self.cancel_epoch, my_epoch) {
                Ok(Some(dev)) => grabbed.push(dev),
                Ok(None) => {}
                Err(e) => { eprintln!("[aegisd] evdev grab warning: {e}"); last_err = Some(e); }
            }
        }
        if self.cancel_epoch.load(Ordering::Acquire) != my_epoch { return Ok(self.list_status()); }
        if grabbed.is_empty() { return match last_err { Some(e) => Err(e), None => Ok(self.list_status()) }; }

        {
            let mut st = lock_or_recover(&self.status);
            st.active = true; st.instance_id = Some(cfg.instance_id);
            st.evdev_sock_path = Some(cfg.evdev_sock_path.clone());
            st.grabbed_paths = grabbed.iter().map(|d| d.path.clone()).collect();
            st.grabbed_keyboard = cfg.grab_keyboard && grabbed.iter().any(|d| d.is_keyboard);
            st.grabbed_mouse = cfg.grab_mouse && grabbed.iter().any(|d| d.is_mouse);
            st.grab_epoch = st.grab_epoch.saturating_add(1); st.released_by_hotkey = false;
        }
        let (cfg_c, wake_c, stop_c) = (cfg.clone(), Arc::clone(&wake_fd), Arc::clone(&stop));
        let (ep_c, st_c, done_c) = (Arc::clone(&self.cancel_epoch), Arc::clone(&self.status), Arc::clone(&done));
        let jh = thread::Builder::new().name(format!("evdev-grab-{}", cfg.instance_id)).spawn(move || {
            grab_loop::run_grab_worker(cfg_c, sock, grabbed, wake_c, stop_c, ep_c, my_epoch, st_c, done_c);
        }).map_err(|e| {
            let mut st = lock_or_recover(&self.status);
            st.active = false; st.instance_id = None; st.evdev_sock_path = None;
            st.grabbed_paths.clear(); st.grabbed_keyboard = false; st.grabbed_mouse = false;
            format!("spawn evdev grab worker failed: {e}")
        })?;
        *lock_or_recover(&self.worker) = Some(ActiveWorker { cfg, stop, done, wake_fd, join: Some(jh) });
        Ok(self.list_status())
    }

    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    fn start_grab_session_locked(&self, _: GrabConfig, _: u64) -> Result<ExternalInputStatus, String> {
        Ok(self.list_status())
    }
}

impl Drop for ExternalInputManager {
    fn drop(&mut self) { self.release_all_urgent(); }
}
