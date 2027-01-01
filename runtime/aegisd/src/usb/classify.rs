//! Fail-closed sysfs USB classifier, Non-Boot HID input double-guard, and host scanner.
//! Positive all-interfaces allowlist: EVERY interface MUST match, hard-blocking storage (`0x08`),
//! hubs (`0x09`), MTP/PTP (`0x06`), audio (`0x01`), video (`0x0E`), NICs/BT (`0x02/{06,0C,0D,0E}`,
//! `0xE0`), Boot HID K+M (`0x03/0x01/{1,2}`), and any composite device containing them.

use aegis_proto::{UsbDeviceInfo, UsbDeviceKind};
use std::fs;
use std::mem::MaybeUninit;
use std::os::unix::io::AsRawFd;
use std::path::Path;

use crate::evdev::classify::{
    classify_caps, eviocgbit, eviocgprop, test_bit, ABS_MT_POSITION_X, ABS_MT_SLOT, BUS_USB,
    EV_ABS, EV_KEY, EV_REL, INPUT_PROP_DIRECT,
};
use crate::sys::{open_cloexec, to_cstr};

pub(crate) const USB_DEVICE_MAJOR: u32 = 189;
pub(crate) const CDC_ACM_TTY_MAJOR: u32 = 166;
const SYSFS_USB_DEVICES: &str = "/sys/bus/usb/devices";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct UsbInterfaceTriple { pub class: u8, pub subclass: u8, pub protocol: u8 }

#[derive(Debug, Clone)]
pub(crate) struct ScannedUsbDevice {
    pub info: UsbDeviceInfo,
    pub usb_rdev: libc::dev_t,
    pub tty_rdevs: Vec<(String, libc::dev_t)>,
    pub num_interfaces: u32,
}

#[inline]
#[allow(clippy::unnecessary_cast)]
pub(crate) fn rdev_major(rdev: libc::dev_t) -> u32 { libc::major(rdev) as u32 }

/// Strictly validate USB sysfs port ID: `^[0-9]+-[0-9]+(\.[0-9]+)*$`, len `3..=32`.
pub(crate) fn is_valid_sysfs_id(s: &str) -> bool {
    if !(3..=32).contains(&s.len()) { return false; }
    let Some((bus, ports)) = s.split_once('-') else { return false };
    !bus.is_empty()
        && bus.bytes().all(|b| b.is_ascii_digit())
        && !ports.is_empty()
        && ports.split('.').all(|seg| !seg.is_empty() && seg.bytes().all(|b| b.is_ascii_digit()))
}

pub(crate) fn is_valid_tty_acm_name(name: &str) -> bool {
    name.strip_prefix("ttyACM")
        .is_some_and(|s| !s.is_empty() && s.len() <= 6 && s.bytes().all(|b| b.is_ascii_digit()))
}

fn is_valid_event_name(name: &str) -> bool {
    name.strip_prefix("event")
        .is_some_and(|s| !s.is_empty() && s.len() <= 6 && s.bytes().all(|b| b.is_ascii_digit()))
}

/// Fail-closed Non-Boot HID input double-guard: returns `true` (forbidden) for touchscreen
/// (`INPUT_PROP_DIRECT`, `ABS_MT_POSITION_X`, `ABS_MT_SLOT`) or K/M per `evdev::classify`.
pub(crate) fn is_forbidden_hid_input_caps(
    props: &[u8],
    ev_bits: &[u8],
    key_bits: &[u8],
    rel_bits: &[u8],
    abs_bits: &[u8],
) -> bool {
    test_bit(props, INPUT_PROP_DIRECT)
        || (test_bit(ev_bits, EV_ABS as usize)
            && (test_bit(abs_bits, ABS_MT_POSITION_X) || test_bit(abs_bits, ABS_MT_SLOT)))
        || classify_caps(BUS_USB, props, ev_bits, key_bits, rel_bits, abs_bits).is_some()
}

/// Positive all-interfaces allowlist classifier (`>= 1` non-`0x0A` interface required).
/// Priority: `CdcSerial` > `VendorRaw` > `Application` > `SmartCard` > `NonBootHid`.
pub(crate) fn classify_interfaces(
    interfaces: &[UsbInterfaceTriple],
    has_forbidden_hid_input: bool,
) -> Option<UsbDeviceKind> {
    if interfaces.is_empty() { return None; }
    let (mut cdc, mut vendor, mut app, mut ccid, mut hid, mut non_data) =
        (false, false, false, false, false, 0usize);

    for iface in interfaces {
        match (iface.class, iface.subclass, iface.protocol) {
            (0x02, 0x02, _) => { cdc = true; non_data += 1; }
            (0x0A, _, _) => {} // CDC Data companion only; never sufficient alone.
            (0xFF, _, _) => { vendor = true; non_data += 1; }
            (0xFE, _, _) => { app = true; non_data += 1; }
            (0x0B, _, _) => { ccid = true; non_data += 1; }
            (0x03, 0x00, 0x00) => {
                if has_forbidden_hid_input { return None; }
                hid = true;
                non_data += 1;
            }
            _ => return None,
        }
    }
    if non_data == 0 { return None; }
    if cdc { Some(UsbDeviceKind::CdcSerial) }
    else if vendor { Some(UsbDeviceKind::VendorRaw) }
    else if app { Some(UsbDeviceKind::Application) }
    else if ccid { Some(UsbDeviceKind::SmartCard) }
    else if hid { Some(UsbDeviceKind::NonBootHid) }
    else { None }
}

/// Verify host char device path via `lstat(2)` (rejects symlinks) and exact major number.
pub(crate) fn lstat_chr_dev(path: &str, expected_major: u32) -> Option<libc::dev_t> {
    let cpath = to_cstr(path, "dev path").ok()?;
    let mut st = MaybeUninit::<libc::stat>::uninit();
    // SAFETY: `cpath` is a valid NUL-terminated C string and `st` is writable `libc::stat` storage.
    if unsafe { libc::lstat(cpath.as_ptr(), st.as_mut_ptr()) } != 0 {
        return None;
    }
    // SAFETY: `libc::lstat` returned 0, guaranteeing `st` is fully initialized.
    let st = unsafe { st.assume_init() };
    if (st.st_mode & libc::S_IFMT) != libc::S_IFCHR {
        return None;
    }
    #[allow(clippy::unnecessary_cast)]
    let rdev = st.st_rdev as libc::dev_t;
    (rdev_major(rdev) == expected_major).then_some(rdev)
}

fn read_u16_dec(p: &Path) -> Option<u16> { fs::read_to_string(p).ok()?.trim().parse().ok() }
fn read_u16_hex(p: &Path) -> Option<u16> { u16::from_str_radix(fs::read_to_string(p).ok()?.trim(), 16).ok() }
fn read_u8_hex(p: &Path) -> Option<u8> { u8::from_str_radix(fs::read_to_string(p).ok()?.trim(), 16).ok() }

fn read_clean_label(p: &Path) -> String {
    fs::read_to_string(p)
        .ok()
        .map(|s| s.trim().chars().filter(|c| !c.is_control()).take(128).collect())
        .unwrap_or_default()
}

fn is_real_dir(e: &fs::DirEntry) -> bool {
    e.file_type().map(|ft| ft.is_dir() && !ft.is_symlink()).unwrap_or(false)
}

fn is_real_dir_path(p: &Path) -> bool {
    fs::symlink_metadata(p).map(|m| m.is_dir() && !m.file_type().is_symlink()).unwrap_or(false)
}

fn ioctl_read_bits(fd: std::os::unix::io::RawFd, req: u32, buf: &mut [u8]) -> libc::c_int {
    // SAFETY: `fd` is a valid open evdev FD and `buf` has `buf.len()` writable bytes matching `req`.
    unsafe { libc::ioctl(fd, req as libc::Ioctl, buf.as_mut_ptr()) }
}

/// Fail-closed check of `/dev/input/<eventN>`: returns `true` (forbidden) if unreadable or K/M/touch.
fn is_evdev_event_forbidden(event_name: &str) -> bool {
    let Ok(cpath) = to_cstr(&format!("/dev/input/{event_name}"), "evdev path") else { return true };
    let Ok(fd) = open_cloexec(&cpath, libc::O_RDONLY | libc::O_NONBLOCK | libc::O_NOFOLLOW, 0) else {
        return true;
    };
    let raw = fd.as_raw_fd();
    let (mut props, mut ev, mut key, mut rel, mut abs) = ([0u8; 4], [0u8; 4], [0u8; 96], [0u8; 4], [0u8; 8]);
    let _ = ioctl_read_bits(raw, eviocgprop(props.len()), &mut props);
    if ioctl_read_bits(raw, eviocgbit(0, ev.len()), &mut ev) < 0 {
        return true;
    }
    let _ = ioctl_read_bits(raw, eviocgbit(EV_KEY as u32, key.len()), &mut key);
    let _ = ioctl_read_bits(raw, eviocgbit(EV_REL as u32, rel.len()), &mut rel);
    let _ = ioctl_read_bits(raw, eviocgbit(EV_ABS as u32, abs.len()), &mut abs);
    is_forbidden_hid_input_caps(&props, &ev, &key, &rel, &abs)
}

fn check_input_dir_forbidden(input_dir: &Path) -> bool {
    let Ok(inputs) = fs::read_dir(input_dir) else { return false };
    for inp in inputs.flatten().filter(is_real_dir) {
        if !inp.file_name().to_str().is_some_and(|n| n.starts_with("input")) {
            continue;
        }
        let Ok(children) = fs::read_dir(inp.path()) else { continue };
        for child in children.flatten().filter(is_real_dir) {
            if let Some(ename) = child.file_name().to_str() {
                if is_valid_event_name(ename) && is_evdev_event_forbidden(ename) {
                    return true;
                }
            }
        }
    }
    false
}

/// Bounded real-dir scan under a USB interface for `input/input*/event*` or `<hid>/input/input*/event*`.
fn iface_has_forbidden_hid_input(iface_dir: &Path) -> bool {
    let direct = iface_dir.join("input");
    if is_real_dir_path(&direct) && check_input_dir_forbidden(&direct) {
        return true;
    }
    let Ok(entries) = fs::read_dir(iface_dir) else { return false };
    for ent in entries.flatten().filter(is_real_dir) {
        let fname = ent.file_name();
        let Some(name) = fname.to_str() else { continue };
        if matches!(name, "input" | "power" | "tty" | "hidraw" | "usbmisc") || name.starts_with("ep_") {
            continue;
        }
        let sub = ent.path().join("input");
        if is_real_dir_path(&sub) && check_input_dir_forbidden(&sub) {
            return true;
        }
    }
    false
}

/// Probe and verify a single USB device by `sysfs_id` against the positive allowlist and host `/dev`.
pub(crate) fn probe_single_usb_device(sysfs_id: &str) -> Option<ScannedUsbDevice> {
    if !is_valid_sysfs_id(sysfs_id) { return None; }
    let dev_dir = Path::new(SYSFS_USB_DEVICES).join(sysfs_id);
    if read_u8_hex(&dev_dir.join("bDeviceClass")) == Some(0x09) { return None; }
    let (bus, devnum) = (read_u16_dec(&dev_dir.join("busnum"))?, read_u16_dec(&dev_dir.join("devnum"))?);
    if bus == 0 || devnum == 0 { return None; }
    let (vendor_id, product_id) = (read_u16_hex(&dev_dir.join("idVendor"))?, read_u16_hex(&dev_dir.join("idProduct"))?);
    let iface_prefix = format!("{sysfs_id}:");

    let (mut interfaces, mut iface_dirs, mut tty_rdevs) = (Vec::new(), Vec::new(), Vec::new());
    for ent in fs::read_dir(&dev_dir).ok()?.flatten().filter(is_real_dir) {
        let fname = ent.file_name();
        if !fname.to_str().is_some_and(|n| n.starts_with(&iface_prefix)) { continue; }
        let ipath = ent.path();
        interfaces.push(UsbInterfaceTriple {
            class: read_u8_hex(&ipath.join("bInterfaceClass"))?,
            subclass: read_u8_hex(&ipath.join("bInterfaceSubClass"))?,
            protocol: read_u8_hex(&ipath.join("bInterfaceProtocol"))?,
        });
        if let Ok(ttys) = fs::read_dir(ipath.join("tty")) {
            for tent in ttys.flatten() {
                if let Some(tname) = tent.file_name().to_str().filter(|s| is_valid_tty_acm_name(s)) {
                    let host_tty = format!("/dev/{tname}");
                    if let Some(rdev) = lstat_chr_dev(&host_tty, CDC_ACM_TTY_MAJOR) {
                        tty_rdevs.push((host_tty, rdev));
                    }
                }
            }
        }
        iface_dirs.push(ipath);
    }

    let has_non_boot_hid = interfaces.iter().any(|i| (i.class, i.subclass, i.protocol) == (0x03, 0x00, 0x00));
    let has_forbidden_hid = has_non_boot_hid && iface_dirs.iter().any(|d| iface_has_forbidden_hid_input(d));
    let kind = classify_interfaces(&interfaces, has_forbidden_hid)?;

    let dev_node = format!("/dev/bus/usb/{bus:03}/{devnum:03}");
    let usb_rdev = lstat_chr_dev(&dev_node, USB_DEVICE_MAJOR)?;
    tty_rdevs.sort_by(|a, b| a.0.cmp(&b.0));
    tty_rdevs.dedup_by(|a, b| a.0 == b.0);
    let tty_nodes: Vec<String> = tty_rdevs.iter().map(|(p, _)| p.clone()).collect();
    let num_interfaces = read_u16_dec(&dev_dir.join("bNumInterfaces")).map(u32::from).unwrap_or(0).max(interfaces.len() as u32);

    Some(ScannedUsbDevice {
        info: UsbDeviceInfo {
            sysfs_id: sysfs_id.to_string(), bus, devnum, vendor_id, product_id,
            product_name: read_clean_label(&dev_dir.join("product")),
            manufacturer: read_clean_label(&dev_dir.join("manufacturer")),
            kind, dev_node, tty_nodes, attached_instance_id: None, attached_paths: Vec::new(),
        },
        usb_rdev, tty_rdevs, num_interfaces,
    })
}

/// Scan `/sys/bus/usb/devices/` and return all allowlisted, host-verified USB peripherals sorted by `sysfs_id`.
pub(crate) fn scan_usb_devices() -> Vec<ScannedUsbDevice> {
    let Ok(entries) = fs::read_dir(SYSFS_USB_DEVICES) else { return Vec::new() };
    let mut ids: Vec<String> = entries
        .flatten()
        .filter_map(|e| e.file_name().to_str().filter(|s| is_valid_sysfs_id(s)).map(str::to_owned))
        .collect();
    ids.sort();
    ids.into_iter().filter_map(|id| probe_single_usb_device(&id)).collect()
}
