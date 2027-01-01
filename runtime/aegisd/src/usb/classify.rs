//! Fail-closed sysfs USB classifier, 3-layer defense-in-depth hardening, Non-Boot HID input
//! double-guard, and host scanner.
//! Layer 0: Positive all-interfaces allowlist (`0x02/0x02`, `0x0A` companion, `0xFF`, `0xFE`,
//! `0x0B`, guarded `0x03/0x00/0x00`).
//! Layer 1: Sysfs interface child host-subsystem blocklist (`net`, `sound`, `video4linux`,
//! `bluetooth`, `block`, `mmc_host`, `scsi_host`, `host*`, `target*`, `wwan`, `dvb`, non-HID `input`,
//! non-CDC-ACM `tty*`).
//! Layer 2: Strict positive bound kernel driver allowlist (`<dev>/driver == "usb"`; `<iface>/driver`
//! in `{None, "usbfs", "cdc_acm", "usbhid"}`).
//! Layer 3: Multi-configuration raw `<dev>/descriptors` TLV audit across ALL configurations
//! (closes pre-bind races, `USBDEVFS_SETCONFIGURATION` bypasses, and inactive-config stealth HID).

use aegis_proto::{UsbDeviceInfo, UsbDeviceKind};
use std::fs;
use std::io::{self, Read};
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
pub(crate) const MAX_USB_DESCRIPTORS_BYTES: usize = 65_536;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct UsbInterfaceTriple { pub class: u8, pub subclass: u8, pub protocol: u8 }

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct UsbConfigDescriptors {
    pub config_value: u8,
    pub interfaces: Vec<UsbInterfaceTriple>,
}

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

/// Layer 1: Reject direct sysfs child directories belonging to host-managed non-serial subsystems.
pub(crate) fn is_forbidden_iface_child_dir(name: &str, triple: UsbInterfaceTriple) -> bool {
    if matches!(
        name,
        "net"
            | "sound"
            | "video4linux"
            | "bluetooth"
            | "block"
            | "ieee80211"
            | "rfkill"
            | "drm"
            | "media"
            | "rc"
            | "nvme"
            | "wwan"
            | "dvb"
            | "mmc_host"
            | "scsi_host"
    ) {
        return true;
    }
    if name.strip_prefix("host").is_some_and(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())) {
        return true;
    }
    if name.strip_prefix("target").is_some_and(|s| s.bytes().next().is_some_and(|b| b.is_ascii_digit())) {
        return true;
    }
    if name == "input" && (triple.class, triple.subclass, triple.protocol) != (0x03, 0x00, 0x00) {
        return true;
    }
    if name.starts_with("ttyUSB")
        || (name == "tty" && (triple.class, triple.subclass) != (0x02, 0x02))
    {
        return true;
    }
    false
}

/// Layer 2a: Fail-closed device-level `<dev>/driver` check — MUST bind generic `"usb"` driver.
pub(crate) fn is_allowed_device_driver(driver: Option<&str>) -> bool {
    driver == Some("usb")
}

/// Layer 2b: Fail-closed interface-level `<iface>/driver` positive allowlist.
/// Keeps `None` (unbound) and `"usbfs"` (active `libusb` claim) allowed across allowlisted classes;
/// binds `"cdc_acm"` to CDC-ACM/Data and `"usbhid"` strictly to Non-Boot HID (`0x03/0x00/0x00`).
pub(crate) fn is_allowed_interface_driver(driver: Option<&str>, triple: UsbInterfaceTriple) -> bool {
    match driver {
        None | Some("usbfs") => true,
        Some("cdc_acm") => (triple.class, triple.subclass) == (0x02, 0x02) || triple.class == 0x0A,
        Some("usbhid") => (triple.class, triple.subclass, triple.protocol) == (0x03, 0x00, 0x00),
        Some(_) => false,
    }
}

/// Layer 3a: Strict bounded TLV parser for raw sysfs `<dev>/descriptors` across ALL configurations.
/// Returns `None` (fail-closed) on hub device descriptor, oversize, malformed/zero-length/truncated
/// descriptors, orphaned interface descriptors, or missing configurations.
pub(crate) fn parse_all_descriptor_configs(buf: &[u8]) -> Option<Vec<UsbConfigDescriptors>> {
    if buf.len() < 18 || buf.len() > MAX_USB_DESCRIPTORS_BYTES {
        return None;
    }
    // Initial 18-byte USB Device Descriptor (`bLength == 18`, `bDescriptorType == 0x01`).
    if buf[0] != 18 || buf[1] != 0x01 || buf[4] == 0x09 || buf[17] == 0 {
        return None;
    }
    let expected_configs = buf[17] as usize;
    let mut configs: Vec<UsbConfigDescriptors> = Vec::new();
    let mut off = 18usize;
    while off < buf.len() {
        if off + 2 > buf.len() {
            return None;
        }
        let blen = buf[off] as usize;
        let btype = buf[off + 1];
        if blen < 2 || off.checked_add(blen).is_none_or(|end| end > buf.len()) {
            return None;
        }
        match btype {
            0x02 => {
                // USB Configuration Descriptor (`bLength >= 9`, `bConfigurationValue` at offset 5).
                if blen < 9 {
                    return None;
                }
                configs.push(UsbConfigDescriptors {
                    config_value: buf[off + 5],
                    interfaces: Vec::new(),
                });
            }
            0x04 => {
                // USB Interface Descriptor (`bLength >= 9`, class/subclass/protocol at offsets 5..8).
                if blen < 9 {
                    return None;
                }
                let cfg = configs.last_mut()?;
                cfg.interfaces.push(UsbInterfaceTriple {
                    class: buf[off + 5],
                    subclass: buf[off + 6],
                    protocol: buf[off + 7],
                });
            }
            _ => {}
        }
        off += blen;
    }
    if configs.len() != expected_configs || configs.iter().any(|c| c.interfaces.is_empty()) {
        return None;
    }
    Some(configs)
}

/// Layer 3b: Validate EVERY configuration in `<dev>/descriptors` against the positive allowlist.
/// Inactive configurations (`config_value != active_config`) forbid `0x03` HID entirely because
/// sysfs has no child `input*` nodes to inspect before `USBDEVFS_SETCONFIGURATION`.
pub(crate) fn validate_all_descriptor_configs(
    buf: &[u8],
    active_config: u8,
    active_has_forbidden_hid: bool,
) -> bool {
    let Some(configs) = parse_all_descriptor_configs(buf) else {
        return false;
    };
    let mut saw_active = false;
    for cfg in &configs {
        let is_active = cfg.config_value == active_config;
        if is_active {
            saw_active = true;
        }
        let forbid_hid = !is_active || active_has_forbidden_hid;
        if classify_interfaces(&cfg.interfaces, forbid_hid).is_none() {
            return false;
        }
    }
    saw_active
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

fn read_u8_dec(p: &Path) -> Option<u8> { fs::read_to_string(p).ok()?.trim().parse().ok() }
fn read_u16_dec(p: &Path) -> Option<u16> { fs::read_to_string(p).ok()?.trim().parse().ok() }
fn read_u16_hex(p: &Path) -> Option<u16> { u16::from_str_radix(fs::read_to_string(p).ok()?.trim(), 16).ok() }
fn read_u8_hex(p: &Path) -> Option<u8> { u8::from_str_radix(fs::read_to_string(p).ok()?.trim(), 16).ok() }

/// Read `<dir>/driver` symlink basename; `Ok(None)` strictly on `ENOENT`, `Err` on any other error.
pub(crate) fn read_sysfs_driver_name(dir: &Path) -> io::Result<Option<String>> {
    match fs::read_link(dir.join("driver")) {
        Ok(target) => {
            let name = target
                .file_name()
                .and_then(|n| n.to_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "invalid driver symlink"))?;
            Ok(Some(name.to_owned()))
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

/// Bounded read of `<dev>/descriptors` (`<= MAX_USB_DESCRIPTORS_BYTES`), fail-closed on oversize.
fn read_bounded_descriptors(path: &Path) -> Option<Vec<u8>> {
    let file = fs::File::open(path).ok()?;
    let mut buf = Vec::new();
    file.take((MAX_USB_DESCRIPTORS_BYTES + 1) as u64).read_to_end(&mut buf).ok()?;
    (buf.len() <= MAX_USB_DESCRIPTORS_BYTES).then_some(buf)
}

/// Fail-closed check of direct real-dir children of `<iface_dir>` for blocked host subsystems.
pub(crate) fn iface_has_forbidden_subsystem(iface_dir: &Path, triple: UsbInterfaceTriple) -> bool {
    let Ok(entries) = fs::read_dir(iface_dir) else { return true };
    for ent in entries.flatten().filter(is_real_dir) {
        if let Some(name) = ent.file_name().to_str() {
            if is_forbidden_iface_child_dir(name, triple) {
                return true;
            }
        }
    }
    false
}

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

/// Probe and verify a single USB device by `sysfs_id` against all 3 defense layers and host `/dev`.
pub(crate) fn probe_single_usb_device(sysfs_id: &str) -> Option<ScannedUsbDevice> {
    if !is_valid_sysfs_id(sysfs_id) { return None; }
    let dev_dir = Path::new(SYSFS_USB_DEVICES).join(sysfs_id);
    if read_u8_hex(&dev_dir.join("bDeviceClass")) == Some(0x09) { return None; }
    // Layer 2a: Fail-closed device-level driver check (blocks `r8152-cfgselector` and mid-enum).
    let dev_driver = read_sysfs_driver_name(&dev_dir).ok()?;
    if !is_allowed_device_driver(dev_driver.as_deref()) { return None; }

    let active_config = read_u8_dec(&dev_dir.join("bConfigurationValue"))?;
    let (bus, devnum) = (read_u16_dec(&dev_dir.join("busnum"))?, read_u16_dec(&dev_dir.join("devnum"))?);
    if bus == 0 || devnum == 0 { return None; }
    let (vendor_id, product_id) = (read_u16_hex(&dev_dir.join("idVendor"))?, read_u16_hex(&dev_dir.join("idProduct"))?);
    let iface_prefix = format!("{sysfs_id}:");

    let (mut interfaces, mut iface_dirs, mut tty_rdevs) = (Vec::new(), Vec::new(), Vec::new());
    for ent in fs::read_dir(&dev_dir).ok()?.flatten().filter(is_real_dir) {
        let fname = ent.file_name();
        if !fname.to_str().is_some_and(|n| n.starts_with(&iface_prefix)) { continue; }
        let ipath = ent.path();
        let triple = UsbInterfaceTriple {
            class: read_u8_hex(&ipath.join("bInterfaceClass"))?,
            subclass: read_u8_hex(&ipath.join("bInterfaceSubClass"))?,
            protocol: read_u8_hex(&ipath.join("bInterfaceProtocol"))?,
        };
        // Layer 1: Block host-managed non-serial subsystems under any interface.
        if iface_has_forbidden_subsystem(&ipath, triple) { return None; }
        // Layer 2b: Strict positive interface-level bound kernel driver allowlist.
        let iface_driver = read_sysfs_driver_name(&ipath).ok()?;
        if !is_allowed_interface_driver(iface_driver.as_deref(), triple) { return None; }

        interfaces.push(triple);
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
    // Layer 3: Multi-configuration raw descriptor TLV audit across ALL configurations.
    let raw_desc = read_bounded_descriptors(&dev_dir.join("descriptors"))?;
    if !validate_all_descriptor_configs(&raw_desc, active_config, has_forbidden_hid) {
        return None;
    }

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
