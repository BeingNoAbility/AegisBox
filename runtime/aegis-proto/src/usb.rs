//! Milestone 2 (P1a): Single-device `libusb` (`/dev/bus/usb/BBB/DDD`) + stock `cdc_acm`
//! (`/dev/ttyACM*`) USB passthrough wire protocol types (`DAEMON_PROTOCOL_REV >= 8`).

use serde::{Deserialize, Serialize};

/// Fail-closed positive-allowlist USB device category.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum UsbDeviceKind {
    /// CDC-ACM serial device (`0x02/0x02` + `0x0A`, e.g. RP2040, ESP32-S3/C3, STM32 VCP, Arduino).
    CdcSerial,
    /// Vendor-specific raw `libusb` device (`0xFF`, e.g. ST-Link, J-Link, CMSIS-DAP v2, RTL-SDR, Logic Analyzer).
    VendorRaw,
    /// Application-specific device (`0xFE`, e.g. DFU `0xFE/0x01`, USBTMC `0xFE/0x03`).
    Application,
    /// CCID SmartCard reader (`0x0B`).
    SmartCard,
    /// Non-boot raw HID device (`0x03/0x00/0x00`) verified free of keyboard/mouse/touch `input*` nodes.
    NonBootHid,
}

/// Active container process holding an open FD to a revoked raw `usbfs` device node.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UsbActiveHolder {
    pub pid: i32,
    pub comm: String,
}

/// Single allowlisted host USB peripheral eligible for exclusive 1:1 passthrough to a Desktop Linux host.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UsbDeviceInfo {
    /// Sysfs port path under `/sys/bus/usb/devices/` (e.g. `"3-1"` or `"1-1.2"`).
    pub sysfs_id: String,
    pub bus: u16,
    pub devnum: u16,
    pub vendor_id: u16,
    pub product_id: u16,
    #[serde(default)]
    pub product_name: String,
    #[serde(default)]
    pub manufacturer: String,
    pub kind: UsbDeviceKind,
    /// Host `usbfs` char device path (e.g. `"/dev/bus/usb/003/002"`).
    pub dev_node: String,
    /// Host kernel-bound `cdc_acm` TTY char device paths (e.g. `["/dev/ttyACM0"]`).
    #[serde(default)]
    pub tty_nodes: Vec<String>,
    /// Desktop Linux instance ID currently holding the exclusive lease, if attached.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub attached_instance_id: Option<u32>,
    /// Guest `/dev/...` paths currently injected into `attached_instance_id` (e.g. `["/dev/ttyACM0", "/dev/bus/usb/003/002"]`).
    #[serde(default)]
    pub attached_paths: Vec<String>,
}

/// Authoritative snapshot of allowlisted USB devices and active leases returned by `aegisd`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct UsbDevicesSnapshot {
    pub generation: u64,
    #[serde(default)]
    pub devices: Vec<UsbDeviceInfo>,
}

/// Outcome of `DetachUsbDevice`, distinguishing clean detach from active raw-`usbfs` FD holders.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UsbDetachOutcome {
    pub sysfs_id: String,
    pub detached: bool,
    pub nodes_removed: bool,
    #[serde(default)]
    pub active_holders: Vec<UsbActiveHolder>,
    pub snapshot: UsbDevicesSnapshot,
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{ControlRequest, ControlResponse, DAEMON_PROTOCOL_REV};

    #[test]
    fn usb_passthrough_rpc_and_snapshot_roundtrip() {
        assert_eq!(DAEMON_PROTOCOL_REV, 8);

        let list_json = serde_json::to_string(&ControlRequest::ListUsbDevices).unwrap();
        assert_eq!(list_json, r#"{"op":"list_usb_devices"}"#);
        assert!(matches!(
            serde_json::from_str::<ControlRequest>(&list_json).unwrap(),
            ControlRequest::ListUsbDevices
        ));

        let attach_req = ControlRequest::AttachUsbDevice {
            instance_id: 1,
            sysfs_id: "3-1".into(),
        };
        let attach_json = serde_json::to_string(&attach_req).unwrap();
        assert!(attach_json.contains(r#""op":"attach_usb_device""#));
        assert!(attach_json.contains(r#""sysfs_id":"3-1""#));

        // DetachUsbDevice defaults force_kill_holders to false when omitted on wire
        let detach_parsed: ControlRequest = serde_json::from_str(
            r#"{"op":"detach_usb_device","instance_id":1,"sysfs_id":"3-1"}"#,
        )
        .unwrap();
        match detach_parsed {
            ControlRequest::DetachUsbDevice {
                instance_id,
                sysfs_id,
                force_kill_holders,
            } => {
                assert_eq!(instance_id, 1);
                assert_eq!(sysfs_id, "3-1");
                assert!(!force_kill_holders);
            }
            _ => panic!("expected DetachUsbDevice"),
        }

        let dev = UsbDeviceInfo {
            sysfs_id: "3-1".into(),
            bus: 3,
            devnum: 2,
            vendor_id: 0x2e8a,
            product_id: 0x000a,
            product_name: "Virtual RP2040 CDC-ACM".into(),
            manufacturer: "Raspberry Pi".into(),
            kind: UsbDeviceKind::CdcSerial,
            dev_node: "/dev/bus/usb/003/002".into(),
            tty_nodes: vec!["/dev/ttyACM0".into()],
            attached_instance_id: Some(1),
            attached_paths: vec!["/dev/ttyACM0".into(), "/dev/bus/usb/003/002".into()],
        };
        let snap = UsbDevicesSnapshot {
            generation: 4,
            devices: vec![dev.clone()],
        };
        let outcome = UsbDetachOutcome {
            sysfs_id: "3-1".into(),
            detached: false,
            nodes_removed: true,
            active_holders: vec![UsbActiveHolder {
                pid: 4321,
                comm: "openocd".into(),
            }],
            snapshot: snap.clone(),
        };

        let resp = ControlResponse::Ok {
            message: "ok".into(),
            probe: None,
            instances: None,
            exec: None,
            backup_manifest: None,
            pods: None,
            storage_result: None,
            exchange_files: None,
            exchange_export: None,
            external_input: None,
            usb: Some(snap.clone()),
            usb_detach: Some(outcome.clone()),
            usb_generation: Some(4),
            usb_eligible_count: Some(1),
        };
        let wire = serde_json::to_string(&resp).unwrap();
        assert!(wire.contains(r#""kind":"cdc_serial""#));
        assert!(wire.contains(r#""nodes_removed":true"#));
        assert!(wire.contains(r#""usb_generation":4"#));
        assert!(wire.contains(r#""usb_eligible_count":1"#));
        let back: ControlResponse = serde_json::from_str(&wire).unwrap();
        match back {
            ControlResponse::Ok {
                usb,
                usb_detach,
                usb_generation,
                usb_eligible_count,
                ..
            } => {
                assert_eq!(usb, Some(snap));
                assert_eq!(usb_detach, Some(outcome));
                assert_eq!(usb_generation, Some(4));
                assert_eq!(usb_eligible_count, Some(1));
            }
            _ => panic!("expected Ok"),
        }
    }

    #[test]
    fn usb_device_kind_wire_names_are_canonical_snake_case() {
        for (kind, expected) in [
            (UsbDeviceKind::CdcSerial, r#""cdc_serial""#),
            (UsbDeviceKind::VendorRaw, r#""vendor_raw""#),
            (UsbDeviceKind::Application, r#""application""#),
            (UsbDeviceKind::SmartCard, r#""smart_card""#),
            (UsbDeviceKind::NonBootHid, r#""non_boot_hid""#),
        ] {
            let s = serde_json::to_string(&kind).unwrap();
            assert_eq!(s, expected);
            assert_eq!(serde_json::from_str::<UsbDeviceKind>(&s).unwrap(), kind);
        }
    }
}
