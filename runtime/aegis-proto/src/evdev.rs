//! Wire types and binary protocol constants for P0 external keyboard & mouse
//! `EVIOCGRAB` exclusive passthrough (`aegisd -> Xlorie .xaux/evdev.sock`).

use serde::{Deserialize, Serialize};

/// Binary packet types on root-only `.xaux/evdev.sock` (must stay 1:1 with `aegis_display_proto.h`).
pub const AEGIS_EVDEV_KEY: u32 = 0x20;
pub const AEGIS_EVDEV_REL: u32 = 0x21;
pub const AEGIS_EVDEV_BTN: u32 = 0x22;
pub const AEGIS_EVDEV_SCROLL: u32 = 0x23;
pub const AEGIS_EVDEV_RELEASE_ALL: u32 = 0x24;

/// Release reason codes for `AEGIS_EVDEV_RELEASE_ALL` / `AEGIS_DMSG_EVDEV_RELEASED`.
pub const AEGIS_EVDEV_RELEASE_APP: u8 = 0;
pub const AEGIS_EVDEV_RELEASE_HOTKEY: u8 = 1;
pub const AEGIS_EVDEV_RELEASE_UNPLUG: u8 = 2;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ExternalInputBus {
    Usb,
    Bluetooth,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExternalInputDevice {
    pub path: String,
    pub name: String,
    pub bus: ExternalInputBus,
    pub vendor_id: u16,
    pub product_id: u16,
    pub is_keyboard: bool,
    pub is_mouse: bool,
    #[serde(default)]
    pub grabbed: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExternalInputStatus {
    pub active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub instance_id: Option<u32>,
    #[serde(default)]
    pub grabbed_count: usize,
    #[serde(default)]
    pub grabbed_keyboard: bool,
    #[serde(default)]
    pub grabbed_mouse: bool,
    #[serde(default)]
    pub grab_epoch: u64,
    #[serde(default)]
    pub released_by_hotkey: bool,
    #[serde(default)]
    pub devices: Vec<ExternalInputDevice>,
}
