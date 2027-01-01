//! Unit tests for Milestone 2 (P1a) USB passthrough classifier, Non-Boot HID double-guard,
//! `NETLINK_KOBJECT_UEVENT` parser/sender verification, UAPI constants, and exclusive lease policy.

use aegis_proto::UsbDeviceKind;
use std::collections::HashMap;
use std::mem::size_of;

use super::classify::{
    classify_interfaces, is_forbidden_hid_input_caps, is_valid_sysfs_id, is_valid_tty_acm_name,
    UsbInterfaceTriple,
};
use super::inject::{InjectedNode, UsbDevFsIoctl, TIOCVHANGUP, USBDEVFS_CONNECT, USBDEVFS_IOCTL};
use super::monitor::{is_kernel_uevent_sender, parse_uevent_packet, UeventAction};
use super::{UsbDevIdentity, UsbLease, UsbPassthroughManager};
use crate::evdev::classify::{
    ABS_MT_POSITION_X, ABS_MT_SLOT, BTN_LEFT, EV_ABS, EV_KEY, EV_REL, INPUT_PROP_DIRECT,
    KEY_ENTER, KEY_SPACE, REL_X, REL_Y,
};
use crate::sys::lock_or_recover;

fn iface(class: u8, subclass: u8, protocol: u8) -> UsbInterfaceTriple {
    UsbInterfaceTriple { class, subclass, protocol }
}

fn set_bit(buf: &mut [u8], bit: usize) {
    buf[bit / 8] |= 1u8 << (bit % 8);
}

#[test]
fn sysfs_id_validation_strict_port_path_only() {
    for good in ["1-1", "3-1", "1-1.2", "12-3.4.5", "1-10.2.1.4"] {
        assert!(is_valid_sysfs_id(good), "expected valid: {good}");
    }
    for bad in [
        "", "1-", "-1", "12", "usb1", "usb10", "1-1:1.0", "1-1.", "1-.1", "1-1..2",
        "../1-1", "1-1/2", "1-1\n", "1-1\0", "a-1", "1-a", "1-1-2",
        "1-1.2.3.4.5.6.7.8.9.10.11.12.13.14",
    ] {
        assert!(!is_valid_sysfs_id(bad), "expected rejected: {bad:?}");
    }
    assert!(is_valid_tty_acm_name("ttyACM0") && is_valid_tty_acm_name("ttyACM12"));
    assert!(!is_valid_tty_acm_name("ttyUSB0") && !is_valid_tty_acm_name("ttyACM"));
    assert!(!is_valid_tty_acm_name("ttyACM0/.."));
}

#[test]
fn interface_allowlist_accepts_expected_devices_and_composite_priority() {
    assert_eq!(
        classify_interfaces(&[iface(0x02, 0x02, 0x01), iface(0x0A, 0x00, 0x00)], false),
        Some(UsbDeviceKind::CdcSerial)
    );
    // ESP32-S3 / RP2040 composite CDC-ACM + Vendor JTAG -> CdcSerial priority
    assert_eq!(
        classify_interfaces(&[iface(0x02, 0x02, 0x01), iface(0x0A, 0x00, 0x00), iface(0xFF, 0x00, 0x01)], false),
        Some(UsbDeviceKind::CdcSerial)
    );
    assert_eq!(classify_interfaces(&[iface(0xFF, 0x00, 0x00)], false), Some(UsbDeviceKind::VendorRaw));
    assert_eq!(classify_interfaces(&[iface(0xFE, 0x01, 0x02)], false), Some(UsbDeviceKind::Application));
    assert_eq!(classify_interfaces(&[iface(0xFE, 0x03, 0x00)], false), Some(UsbDeviceKind::Application));
    assert_eq!(classify_interfaces(&[iface(0x0B, 0x00, 0x00)], false), Some(UsbDeviceKind::SmartCard));
    assert_eq!(classify_interfaces(&[iface(0x03, 0x00, 0x00)], false), Some(UsbDeviceKind::NonBootHid));
    assert_eq!(
        classify_interfaces(&[iface(0x03, 0x00, 0x00), iface(0xFF, 0x00, 0x00)], false),
        Some(UsbDeviceKind::VendorRaw)
    );
}

#[test]
fn interface_allowlist_hard_rejects_storage_hub_mtp_audio_video_nic_and_hid_km() {
    assert_eq!(classify_interfaces(&[], false), None);
    assert_eq!(classify_interfaces(&[iface(0x0A, 0x00, 0x00)], false), None);
    // Mass Storage 0x08 alone & composite RP2040 BOOTSEL (0x08 + 0xFF)
    assert_eq!(classify_interfaces(&[iface(0x08, 0x06, 0x50)], false), None);
    assert_eq!(classify_interfaces(&[iface(0x08, 0x06, 0x50), iface(0xFF, 0x00, 0x00)], false), None);
    // Hub 0x09, MTP/PTP 0x06, Audio 0x01, Video 0x0E
    for cls in [0x09u8, 0x06, 0x01, 0x0E] {
        assert_eq!(classify_interfaces(&[iface(cls, 0x01, 0x00)], false), None);
    }
    // USB NICs (0x02/{06,0C,0D,0E}) & Wireless/BT (0xE0)
    for sub in [0x06u8, 0x0C, 0x0D, 0x0E] {
        assert_eq!(classify_interfaces(&[iface(0x02, sub, 0x00)], false), None);
    }
    assert_eq!(classify_interfaces(&[iface(0xE0, 0x01, 0x01)], false), None);
    // Boot HID K+M (0x03/0x01/{1,2}) and Non-Boot HID with forbidden child K/M/touch input
    assert_eq!(classify_interfaces(&[iface(0x03, 0x01, 0x01)], false), None);
    assert_eq!(classify_interfaces(&[iface(0x03, 0x01, 0x02)], false), None);
    assert_eq!(classify_interfaces(&[iface(0x03, 0x00, 0x00)], true), None);
    assert_eq!(
        classify_interfaces(&[iface(0x02, 0x02, 0x01), iface(0x0A, 0x00, 0x00), iface(0x03, 0x00, 0x00)], true),
        None
    );
}

#[test]
fn non_boot_hid_input_double_guard_blocks_keyboard_mouse_and_touchscreen() {
    let (props, ev, key, rel, abs) = ([0u8; 4], [0u8; 4], [0u8; 96], [0u8; 4], [0u8; 8]);
    assert!(!is_forbidden_hid_input_caps(&props, &ev, &key, &rel, &abs));

    let mut direct_props = props;
    set_bit(&mut direct_props, INPUT_PROP_DIRECT);
    assert!(is_forbidden_hid_input_caps(&direct_props, &ev, &key, &rel, &abs));

    for mt in [ABS_MT_POSITION_X, ABS_MT_SLOT] {
        let (mut mt_ev, mut mt_abs) = (ev, abs);
        set_bit(&mut mt_ev, EV_ABS as usize);
        set_bit(&mut mt_abs, mt);
        assert!(is_forbidden_hid_input_caps(&props, &mt_ev, &key, &rel, &mt_abs));
    }

    let (mut kb_ev, mut kb_key) = (ev, key);
    set_bit(&mut kb_ev, EV_KEY as usize);
    set_bit(&mut kb_key, KEY_ENTER);
    set_bit(&mut kb_key, KEY_SPACE);
    for k in (16..=25).chain(30..=38).chain(44..=50) { set_bit(&mut kb_key, k); }
    assert!(is_forbidden_hid_input_caps(&props, &kb_ev, &kb_key, &rel, &abs));

    let (mut m_ev, mut m_key, mut m_rel) = (ev, key, rel);
    set_bit(&mut m_ev, EV_KEY as usize);
    set_bit(&mut m_ev, EV_REL as usize);
    set_bit(&mut m_rel, REL_X as usize);
    set_bit(&mut m_rel, REL_Y as usize);
    set_bit(&mut m_key, BTN_LEFT as usize);
    assert!(is_forbidden_hid_input_caps(&props, &m_ev, &m_key, &m_rel, &abs));
}

#[test]
fn uevent_parser_and_kernel_sender_auth_work() {
    assert!(is_kernel_uevent_sender(libc::AF_NETLINK as u16, 0));
    assert!(!is_kernel_uevent_sender(libc::AF_NETLINK as u16, 1234));
    assert!(!is_kernel_uevent_sender(libc::AF_UNIX as u16, 0));

    let pkt = b"remove@/devices/usb3/3-1\0ACTION=remove\0DEVPATH=/devices/usb3/3-1\0SUBSYSTEM=usb\0DEVNAME=bus/usb/003/002\0DEVTYPE=usb_device\0";
    let n = parse_uevent_packet(pkt).unwrap();
    assert_eq!((n.action, n.subsystem.as_str(), n.devname.as_str(), n.sysfs_id.as_deref()),
        (UeventAction::Remove, "usb", "bus/usb/003/002", Some("3-1")));

    let tty_pkt = b"remove@/devices/usb1/1-1/1-1.2/1-1.2:1.0/tty/ttyACM0\0ACTION=remove\0SUBSYSTEM=tty\0DEVPATH=/devices/usb1/1-1/1-1.2/1-1.2:1.0/tty/ttyACM0\0DEVNAME=ttyACM0\0";
    let tn = parse_uevent_packet(tty_pkt).unwrap();
    assert_eq!((tn.action, tn.subsystem.as_str(), tn.devname.as_str(), tn.sysfs_id.as_deref()),
        (UeventAction::Remove, "tty", "ttyACM0", Some("1-1.2")));

    assert!(parse_uevent_packet(b"add@/devices/virtual/block/loop0\0ACTION=add\0SUBSYSTEM=block\0").is_none());
}

#[test]
fn exclusive_lease_conflict_idempotency_and_uevent_eviction() {
    assert_eq!((TIOCVHANGUP, USBDEVFS_IOCTL, USBDEVFS_CONNECT), (0x5437, 0xC010_5512, 0x5517));
    #[cfg(target_pointer_width = "64")]
    assert_eq!(size_of::<UsbDevFsIoctl>(), 16);

    let rdev = libc::makedev(189, 257);
    let id = UsbDevIdentity { bus: 3, devnum: 2, vendor_id: 0x2e8a, product_id: 0x000a, usb_rdev: rdev };
    let mut map = HashMap::new();
    map.insert("3-1".to_string(), UsbLease {
        sysfs_id: "3-1".into(), instance_id: 1, leader_pid: 4242,
        cgroup_dir: "/sys/fs/cgroup/aegis/inst_1".into(), id,
        dev_node: "/dev/bus/usb/003/002".into(), tty_nodes: vec!["/dev/ttyACM0".into()],
        injected_nodes: vec![InjectedNode { guest_path: "/dev/bus/usb/003/002".into(), rdev }],
        num_interfaces: 2, nodes_removed: false,
    });

    assert_eq!(UsbPassthroughManager::check_attach_policy(&map, 1, 4242, "3-1", id), Ok(true));
    assert_eq!(UsbPassthroughManager::check_attach_policy(&map, 2, 9999, "3-1", id).unwrap_err().0, "USB_BUSY");
    map.get_mut("3-1").unwrap().nodes_removed = true;
    assert_eq!(UsbPassthroughManager::check_attach_policy(&map, 1, 4242, "3-1", id).unwrap_err().0, "USB_BUSY");

    let mgr = UsbPassthroughManager::new();
    let (g0, _) = mgr.telemetry_signal();
    let mut lease = map.remove("3-1").unwrap();
    lease.nodes_removed = false;
    lease.injected_nodes.insert(0, InjectedNode {
        guest_path: "/dev/ttyACM0".into(),
        rdev: libc::makedev(166, 0),
    });
    lock_or_recover(&mgr.leases).insert("3-1".into(), lease);

    // Wrong-instance detach is rejected with USB_BUSY; invalid sysfs_id rejected with USB_ERR
    assert_eq!(mgr.detach_device(2, "3-1", false).unwrap_err().0, "USB_BUSY");
    assert_eq!(mgr.detach_device(1, "../bad", false).unwrap_err().0, "USB_ERR");

    // TTY remove uevent (e.g. libusb_detach_kernel_driver) strips ttyACM0 while keeping usbfs lease
    let tty_rm = parse_uevent_packet(
        b"remove@/devices/usb3/3-1/3-1:1.0/tty/ttyACM0\0ACTION=remove\0SUBSYSTEM=tty\0DEVPATH=/devices/usb3/3-1/3-1:1.0/tty/ttyACM0\0DEVNAME=ttyACM0\0",
    ).unwrap();
    mgr.on_usb_device_removed(&tty_rm);
    {
        let lg = lock_or_recover(&mgr.leases);
        let l = lg.get("3-1").unwrap();
        assert!(l.tty_nodes.is_empty());
        assert_eq!(l.injected_nodes.len(), 1);
    }

    // Whole USB device unplug uevent immediately evicts lease and bumps generation
    let notice = parse_uevent_packet(
        b"remove@/devices/usb3/3-1\0ACTION=remove\0SUBSYSTEM=usb\0DEVPATH=/devices/usb3/3-1\0DEVNAME=bus/usb/003/002\0DEVTYPE=usb_device\0",
    ).unwrap();
    mgr.on_usb_device_removed(&notice);
    assert!(!lock_or_recover(&mgr.leases).contains_key("3-1"));
    assert!(mgr.telemetry_signal().0 > g0);

    // Detaching an unattached valid sysfs_id is idempotent (reconciles snapshot cleanly)
    assert!(mgr.detach_device(1, "9-9", false).unwrap().detached);
}
