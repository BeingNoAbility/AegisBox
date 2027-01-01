//! Fail-closed 3-layer external keyboard & mouse classifier for `/dev/input/event*`.
//! 1. Bus allowlist: strictly `BUS_USB (0x03)` or `BUS_BLUETOOTH (0x05)`.
//! 2. Hard exclusions: `INPUT_PROP_DIRECT`, MT ABS (`ABS_MT_POSITION_X`/`ABS_MT_SLOT`),
//!    stylus (`BTN_TOOL_PEN`), and gamepad (`BTN_GAMEPAD`/`BTN_SOUTH`).
//! 3. Positive match: full QWERTY+Enter+Space keyboard OR `REL_X`+`REL_Y`+`BTN_LEFT` mouse.

use aegis_proto::{ExternalInputBus, ExternalInputDevice};
use std::collections::HashSet;

pub(crate) const BUS_USB: u16 = 0x03;
pub(crate) const BUS_BLUETOOTH: u16 = 0x05;
pub(crate) const INPUT_PROP_DIRECT: usize = 0x01;
pub(crate) const EV_SYN: u16 = 0x00;
pub(crate) const EV_KEY: u16 = 0x01;
pub(crate) const EV_REL: u16 = 0x02;
pub(crate) const EV_ABS: u16 = 0x03;
pub(crate) const SYN_REPORT: u16 = 0x00;
pub(crate) const ABS_MT_SLOT: usize = 0x2f;
pub(crate) const ABS_MT_POSITION_X: usize = 0x35;
pub(crate) const KEY_ENTER: usize = 28;
pub(crate) const KEY_SPACE: usize = 57;
pub(crate) const KEY_RIGHTCTRL: u16 = 97;
pub(crate) const KEY_RIGHTALT: u16 = 100;
pub(crate) const BTN_LEFT: u16 = 0x110;
pub(crate) const BTN_RIGHT: u16 = 0x111;
pub(crate) const BTN_MIDDLE: u16 = 0x112;
pub(crate) const BTN_SIDE: u16 = 0x113;
pub(crate) const BTN_EXTRA: u16 = 0x114;
pub(crate) const BTN_FORWARD: u16 = 0x115;
pub(crate) const BTN_GAMEPAD: usize = 0x130;
pub(crate) const BTN_SOUTH: usize = 0x130;
pub(crate) const BTN_TOOL_PEN: usize = 0x140;
pub(crate) const REL_X: u16 = 0x00;
pub(crate) const REL_Y: u16 = 0x01;
pub(crate) const REL_HWHEEL: u16 = 0x06;
pub(crate) const REL_WHEEL: u16 = 0x08;
pub(crate) const REL_WHEEL_HI_RES: u16 = 0x0b;
pub(crate) const REL_HWHEEL_HI_RES: u16 = 0x0c;

/// Linux generic `_IOC(dir, 'E', nr, size)` encoding (identical on `aarch64` and `x86_64`).
pub(crate) const fn evdev_ioc(dir: u32, nr: u32, size: u32) -> u32 {
    (dir << 30) | (size << 16) | ((b'E' as u32) << 8) | nr
}
pub(crate) const EVIOCGID: u32 = evdev_ioc(2, 0x02, 8);
pub(crate) const EVIOCGRAB: u32 = evdev_ioc(1, 0x90, 4);
pub(crate) const fn eviocgname(len: usize) -> u32 { evdev_ioc(2, 0x06, len as u32) }
pub(crate) const fn eviocgprop(len: usize) -> u32 { evdev_ioc(2, 0x09, len as u32) }
pub(crate) const fn eviocgkey(len: usize) -> u32 { evdev_ioc(2, 0x18, len as u32) }
pub(crate) const fn eviocgbit(ev: u32, len: usize) -> u32 { evdev_ioc(2, 0x20 + ev, len as u32) }

#[inline]
pub(crate) fn test_bit(bits: &[u8], bit: usize) -> bool {
    bits.get(bit / 8)
        .map(|&byte| (byte & (1u8 << (bit % 8))) != 0)
        .unwrap_or(false)
}

/// Fail-closed 3-layer external keyboard/mouse capability classifier (pure, host unit-testable).
pub(crate) fn classify_caps(
    bus: u16,
    props: &[u8],
    ev_bits: &[u8],
    key_bits: &[u8],
    rel_bits: &[u8],
    abs_bits: &[u8],
) -> Option<(ExternalInputBus, bool, bool)> {
    let ext_bus = match bus {
        BUS_USB => ExternalInputBus::Usb,
        BUS_BLUETOOTH => ExternalInputBus::Bluetooth,
        _ => return None,
    };
    if test_bit(props, INPUT_PROP_DIRECT) {
        return None;
    }
    if test_bit(ev_bits, EV_ABS as usize)
        && (test_bit(abs_bits, ABS_MT_POSITION_X) || test_bit(abs_bits, ABS_MT_SLOT))
    {
        return None;
    }
    if test_bit(key_bits, BTN_TOOL_PEN)
        || test_bit(key_bits, BTN_GAMEPAD)
        || test_bit(key_bits, BTN_SOUTH)
    {
        return None;
    }

    let has_ev_key = test_bit(ev_bits, EV_KEY as usize);
    let is_keyboard = has_ev_key
        && test_bit(key_bits, KEY_ENTER)
        && test_bit(key_bits, KEY_SPACE)
        && (16..=25).all(|k| test_bit(key_bits, k))
        && (30..=38).all(|k| test_bit(key_bits, k))
        && (44..=50).all(|k| test_bit(key_bits, k));
    let is_mouse = has_ev_key
        && test_bit(ev_bits, EV_REL as usize)
        && test_bit(rel_bits, REL_X as usize)
        && test_bit(rel_bits, REL_Y as usize)
        && test_bit(key_bits, BTN_LEFT as usize);

    (is_keyboard || is_mouse).then_some((ext_bus, is_keyboard, is_mouse))
}

#[derive(Debug, Clone)]
pub(crate) struct ScannedExternalDevice {
    pub device: ExternalInputDevice,
    pub has_hires_v: bool,
    pub has_hires_h: bool,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[repr(C)]
#[derive(Clone, Copy, Default)]
struct InputId {
    bustype: u16,
    vendor: u16,
    product: u16,
    version: u16,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn ioctl_read_bytes(fd: std::os::unix::io::RawFd, req: u32, buf: &mut [u8]) -> libc::c_int {
    // SAFETY: `fd` is a valid open evdev descriptor and `buf` provides `buf.len()` writable bytes
    // matching the length encoded into `req`.
    unsafe { libc::ioctl(fd, req as libc::Ioctl, buf.as_mut_ptr()) }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn probe_evdev_fd(
    fd: std::os::unix::io::RawFd,
    path: String,
    grabbed: bool,
) -> Option<ScannedExternalDevice> {
    let mut id = InputId::default();
    // SAFETY: `fd` is a valid open evdev FD and `id` is an 8-byte `#[repr(C)]` `input_id`.
    if unsafe { libc::ioctl(fd, EVIOCGID as libc::Ioctl, &mut id) } < 0 {
        return None;
    }

    let mut props = [0u8; 4];
    let mut ev_bits = [0u8; 4];
    let mut key_bits = [0u8; 96];
    let mut rel_bits = [0u8; 4];
    let mut abs_bits = [0u8; 8];
    let _ = ioctl_read_bytes(fd, eviocgprop(props.len()), &mut props);
    if ioctl_read_bytes(fd, eviocgbit(0, ev_bits.len()), &mut ev_bits) < 0 {
        return None;
    }
    let _ = ioctl_read_bytes(fd, eviocgbit(EV_KEY as u32, key_bits.len()), &mut key_bits);
    let _ = ioctl_read_bytes(fd, eviocgbit(EV_REL as u32, rel_bits.len()), &mut rel_bits);
    let _ = ioctl_read_bytes(fd, eviocgbit(EV_ABS as u32, abs_bits.len()), &mut abs_bits);

    let (bus, is_keyboard, is_mouse) =
        classify_caps(id.bustype, &props, &ev_bits, &key_bits, &rel_bits, &abs_bits)?;

    let mut name_buf = [0u8; 128];
    let name_len = ioctl_read_bytes(fd, eviocgname(name_buf.len()), &mut name_buf);
    let name = if name_len > 0 {
        let slice = &name_buf[..(name_len as usize).min(name_buf.len())];
        let end = slice.iter().position(|&b| b == 0).unwrap_or(slice.len());
        let parsed = String::from_utf8_lossy(&slice[..end]).trim().to_string();
        if parsed.is_empty() { "External Input".into() } else { parsed }
    } else {
        "External Input".into()
    };

    Some(ScannedExternalDevice {
        device: ExternalInputDevice {
            path,
            name,
            bus,
            vendor_id: id.vendor,
            product_id: id.product,
            is_keyboard,
            is_mouse,
            grabbed,
        },
        has_hires_v: test_bit(&rel_bits, REL_WHEEL_HI_RES as usize),
        has_hires_h: test_bit(&rel_bits, REL_HWHEEL_HI_RES as usize),
    })
}

/// Scan `/dev/input/event*` and return all external keyboards/mice sorted deterministically by `path`.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn scan_external_devices_detailed(
    grabbed_paths: &HashSet<String>,
) -> Vec<ScannedExternalDevice> {
    use std::os::unix::io::AsRawFd;

    let Ok(entries) = std::fs::read_dir("/dev/input") else {
        return Vec::new();
    };
    let mut paths = Vec::new();
    for entry in entries.flatten() {
        let fname = entry.file_name();
        let Some(name) = fname.to_str() else { continue };
        if let Some(suffix) = name.strip_prefix("event") {
            if !suffix.is_empty() && suffix.bytes().all(|b| b.is_ascii_digit()) {
                paths.push(format!("/dev/input/{name}"));
            }
        }
    }
    paths.sort();

    let mut out = Vec::new();
    for path in paths {
        let Ok(cpath) = crate::sys::to_cstr(&path, "evdev path") else { continue };
        let Ok(fd) = crate::sys::open_cloexec(
            &cpath,
            libc::O_RDONLY | libc::O_NONBLOCK | libc::O_NOFOLLOW,
            0,
        ) else { continue };
        let is_grabbed = grabbed_paths.contains(&path);
        if let Some(dev) = probe_evdev_fd(fd.as_raw_fd(), path, is_grabbed) {
            out.push(dev);
        }
    }
    out
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub(crate) fn scan_external_devices_detailed(_: &HashSet<String>) -> Vec<ScannedExternalDevice> {
    Vec::new()
}

pub(crate) fn scan_external_devices(grabbed_paths: &HashSet<String>) -> Vec<ExternalInputDevice> {
    scan_external_devices_detailed(grabbed_paths)
        .into_iter()
        .map(|s| s.device)
        .collect()
}
