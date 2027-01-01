//! Unit tests for Milestone 2 (P1a) USB passthrough classifier, Non-Boot HID double-guard,
//! `NETLINK_KOBJECT_UEVENT` parser/sender verification, UAPI constants, and exclusive lease policy.

use aegis_proto::UsbDeviceKind;
use std::collections::HashMap;
use std::mem::size_of;

use super::classify::{
    classify_interfaces, iface_has_forbidden_subsystem, is_allowed_device_driver,
    is_allowed_interface_driver, is_forbidden_hid_input_caps, is_forbidden_iface_child_dir,
    is_valid_sysfs_id, is_valid_tty_acm_name, parse_all_descriptor_configs,
    read_sysfs_driver_name, validate_all_descriptor_configs, UsbInterfaceTriple,
    MAX_USB_DESCRIPTORS_BYTES,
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

fn build_raw_descriptors(dev_class: u8, configs: &[(u8, &[UsbInterfaceTriple])]) -> Vec<u8> {
    let mut buf = vec![0u8; 18];
    buf[0] = 18;
    buf[1] = 0x01; // USB_DT_DEVICE
    buf[4] = dev_class;
    buf[17] = configs.len() as u8;
    for &(cfg_val, ifaces) in configs {
        let mut cfg = [0u8; 9];
        cfg[0] = 9;
        cfg[1] = 0x02; // USB_DT_CONFIG
        cfg[4] = ifaces.len() as u8;
        cfg[5] = cfg_val;
        buf.extend_from_slice(&cfg);
        for (idx, tr) in ifaces.iter().enumerate() {
            let mut idesc = [0u8; 9];
            idesc[0] = 9;
            idesc[1] = 0x04; // USB_DT_INTERFACE
            idesc[2] = idx as u8;
            idesc[5] = tr.class;
            idesc[6] = tr.subclass;
            idesc[7] = tr.protocol;
            buf.extend_from_slice(&idesc);
            // Append a standard 7-byte Endpoint Descriptor (0x05) to exercise TLV skipping.
            buf.extend_from_slice(&[7, 0x05, 0x81, 0x02, 0x40, 0x00, 0x00]);
        }
    }
    buf
}

#[test]
fn layer1_host_subsystem_blocklist_blocks_nic_storage_gamepad_and_preserves_acm_and_usbtmc() {
    let vendor = iface(0xFF, 0xFF, 0x00);
    let acm = iface(0x02, 0x02, 0x01);
    let cdc_data = iface(0x0A, 0x00, 0x00);
    let non_boot_hid = iface(0x03, 0x00, 0x00);
    let usbtmc = iface(0xFE, 0x03, 0x00);

    for blocked in [
        "net", "sound", "video4linux", "bluetooth", "block", "ieee80211", "rfkill",
        "drm", "media", "rc", "nvme", "wwan", "dvb", "mmc_host", "scsi_host",
        "host0", "host12", "target0:0:0", "input", "tty", "ttyUSB0",
    ] {
        assert!(is_forbidden_iface_child_dir(blocked, vendor), "vendor must block {blocked}");
    }
    // `cdc_acm` legitimately owns `tty/` on 0x02/0x02, while `0x0A` / `0xFF` never do.
    assert!(!is_forbidden_iface_child_dir("tty", acm));
    assert!(is_forbidden_iface_child_dir("tty", cdc_data));
    assert!(is_forbidden_iface_child_dir("ttyUSB0", acm));
    // Non-Boot HID `0x03/0x00/0x00` uses evdev double-guard on `input/`, not blanket child block.
    assert!(!is_forbidden_iface_child_dir("input", non_boot_hid));
    // Allowed generic sysfs subdirs & `usbmisc` (usbtmc) do not trigger Layer 1.
    for ok in ["power", "ep_00", "ep_81", "hidraw", "usbmisc"] {
        assert!(!is_forbidden_iface_child_dir(ok, vendor), "unexpected block: {ok}");
        assert!(!is_forbidden_iface_child_dir(ok, usbtmc), "unexpected block: {ok}");
    }
}

#[test]
fn layer2_strict_positive_driver_allowlist_blocks_r8152_xpad_rtsx_and_allows_usbfs_transitions() {
    assert!(is_allowed_device_driver(Some("usb")));
    assert!(!is_allowed_device_driver(None));
    assert!(!is_allowed_device_driver(Some("r8152-cfgselector")));
    assert!(!is_allowed_device_driver(Some("hub")));

    let vendor = iface(0xFF, 0xFF, 0x00);
    let acm = iface(0x02, 0x02, 0x01);
    let cdc_data = iface(0x0A, 0x00, 0x00);
    let hid = iface(0x03, 0x00, 0x00);

    // Unbound (None) and active libusb claim ("usbfs") remain allowed across allowlisted classes.
    for tr in [vendor, acm, cdc_data, hid] {
        assert!(is_allowed_interface_driver(None, tr));
        assert!(is_allowed_interface_driver(Some("usbfs"), tr));
    }
    // `cdc_acm` allowed ONLY on 0x02/0x02 and 0x0A; `usbhid` ONLY on 0x03/0x00/0x00.
    assert!(is_allowed_interface_driver(Some("cdc_acm"), acm));
    assert!(is_allowed_interface_driver(Some("cdc_acm"), cdc_data));
    assert!(!is_allowed_interface_driver(Some("cdc_acm"), vendor));
    assert!(is_allowed_interface_driver(Some("usbhid"), hid));
    assert!(!is_allowed_interface_driver(Some("usbhid"), vendor));
    // All host NIC, gamepad, storage, card-reader, modem, and OEM USB-serial drivers rejected.
    for drv in [
        "r8152", "r8153_ecm", "ax88179_178a", "asix", "aqc111", "rtl8150", "xpad", "rtsx_usb",
        "usb-storage", "uas", "snd-usb-audio", "uvcvideo", "btusb", "qmi_wwan", "option",
        "qcserial", "ftdi_sio", "ch341", "cp210x", "pl2303", "hub",
    ] {
        assert!(!is_allowed_interface_driver(Some(drv), vendor), "must reject {drv}");
    }
}

#[test]
fn layer3_multi_config_descriptor_audit_blocks_rtl8153_stealth_hid_and_malformed_tlv() {
    // Realtek RTL8153 (0bda:8153): Config 1 = 0xFF vendor NIC, Config 2 = 0x02/0x06 CDC-ECM!
    let rtl8153 = build_raw_descriptors(
        0x00,
        &[
            (1, &[iface(0xFF, 0xFF, 0x00)]),
            (2, &[iface(0x02, 0x06, 0x00), iface(0x0A, 0x00, 0x00)]),
        ],
    );
    assert!(!validate_all_descriptor_configs(&rtl8153, 1, false));
    assert!(!validate_all_descriptor_configs(&rtl8153, 2, false));

    // Legitimate RP2040 / dummy_udc CDC-ACM + Vendor JTAG single-config device passes cleanly.
    let rp2040 = build_raw_descriptors(
        0xEF,
        &[(1, &[iface(0x02, 0x02, 0x01), iface(0x0A, 0x00, 0x00), iface(0xFF, 0x00, 0x01)])],
    );
    assert!(validate_all_descriptor_configs(&rp2040, 1, false));
    assert!(!validate_all_descriptor_configs(&rp2040, 2, false)); // missing active config

    // Active Non-Boot HID passes only when evdev guard is clean; inactive-config HID ALWAYS fails.
    let active_hid = build_raw_descriptors(0x00, &[(1, &[iface(0x03, 0x00, 0x00)])]);
    assert!(validate_all_descriptor_configs(&active_hid, 1, false));
    assert!(!validate_all_descriptor_configs(&active_hid, 1, true));

    let stealth_hid = build_raw_descriptors(
        0x00,
        &[(1, &[iface(0xFF, 0x00, 0x00)]), (2, &[iface(0x03, 0x00, 0x00)])],
    );
    assert!(!validate_all_descriptor_configs(&stealth_hid, 1, false));

    // Hub device class, zero-length TLV, truncation, bad bNumConfigurations, oversize -> fail-closed.
    let hub = build_raw_descriptors(0x09, &[(1, &[iface(0xFF, 0x00, 0x00)])]);
    assert!(parse_all_descriptor_configs(&hub).is_none());

    let mut zero_len = rp2040.clone();
    zero_len.extend_from_slice(&[0x00, 0x05]);
    assert!(parse_all_descriptor_configs(&zero_len).is_none());

    let mut truncated = rp2040.clone();
    truncated.pop();
    assert!(parse_all_descriptor_configs(&truncated).is_none());

    let mut wrong_ncfg = rp2040.clone();
    wrong_ncfg[17] = 2;
    assert!(parse_all_descriptor_configs(&wrong_ncfg).is_none());

    let oversized = vec![0u8; MAX_USB_DESCRIPTORS_BYTES + 1];
    assert!(parse_all_descriptor_configs(&oversized).is_none());
}

#[test]
fn sysfs_dir_and_driver_symlink_helpers_fail_closed() {
    let base = std::env::temp_dir().join(format!("aegis_usb_cls_test_{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&base);
    let iface_dir = base.join("2-1.4:1.0");
    std::fs::create_dir_all(iface_dir.join("net").join("eth0")).unwrap();
    assert!(iface_has_forbidden_subsystem(&iface_dir, iface(0xFF, 0xFF, 0x00)));
    assert!(iface_has_forbidden_subsystem(&base.join("nonexistent"), iface(0xFF, 0xFF, 0x00)));

    // Unbound interface returns Ok(None) strictly on ENOENT; symlink returns basename.
    assert_eq!(read_sysfs_driver_name(&iface_dir).unwrap(), None);
    #[cfg(unix)]
    {
        std::os::unix::fs::symlink("../../bus/usb/drivers/r8152", iface_dir.join("driver")).unwrap();
        assert_eq!(read_sysfs_driver_name(&iface_dir).unwrap().as_deref(), Some("r8152"));
    }
    let _ = std::fs::remove_dir_all(&base);
}
