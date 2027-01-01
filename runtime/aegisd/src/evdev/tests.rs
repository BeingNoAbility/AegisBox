//! Unit tests for external keyboard & mouse classifier, evdev translation helpers,
//! `RCtrl+RAlt` hotkey tracker, binary packet framing, and `ExternalInputManager` defaults.

use aegis_proto::{
    ExternalInputBus, AEGIS_EVDEV_BTN, AEGIS_EVDEV_KEY, AEGIS_EVDEV_REL, AEGIS_EVDEV_RELEASE_ALL,
    AEGIS_EVDEV_RELEASE_HOTKEY, AEGIS_EVDEV_SCROLL,
};

use super::classify::{
    classify_caps, eviocgbit, eviocgkey, eviocgname, eviocgprop, test_bit, ABS_MT_POSITION_X,
    ABS_MT_SLOT, BTN_EXTRA, BTN_FORWARD, BTN_GAMEPAD, BTN_LEFT, BTN_MIDDLE, BTN_RIGHT, BTN_SIDE,
    BTN_SOUTH, BTN_TOOL_PEN, BUS_BLUETOOTH, BUS_USB, EVIOCGID, EVIOCGRAB, EV_ABS, EV_KEY, EV_REL,
    INPUT_PROP_DIRECT, KEY_ENTER, KEY_RIGHTALT, KEY_RIGHTCTRL, KEY_SPACE, REL_HWHEEL,
    REL_HWHEEL_HI_RES, REL_WHEEL, REL_WHEEL_HI_RES, REL_X, REL_Y,
};
use super::{
    encode_evdev_btn, encode_evdev_key, encode_evdev_rel, encode_evdev_release_all,
    encode_evdev_scroll, map_evdev_button, map_evdev_key, map_evdev_wheel, ExternalInputManager,
    HotkeyTracker,
};

fn set_bit(buf: &mut [u8], bit: usize) { buf[bit / 8] |= 1u8 << (bit % 8); }

fn make_full_kb_bits() -> ([u8; 4], [u8; 96]) {
    let (mut ev, mut key) = ([0u8; 4], [0u8; 96]);
    set_bit(&mut ev, EV_KEY as usize);
    set_bit(&mut key, KEY_ENTER);
    set_bit(&mut key, KEY_SPACE);
    for k in (16..=25).chain(30..=38).chain(44..=50) { set_bit(&mut key, k); }
    (ev, key)
}

fn make_mouse_bits() -> ([u8; 4], [u8; 96], [u8; 4]) {
    let (mut ev, mut key, mut rel) = ([0u8; 4], [0u8; 96], [0u8; 4]);
    set_bit(&mut ev, EV_KEY as usize);
    set_bit(&mut ev, EV_REL as usize);
    set_bit(&mut rel, REL_X as usize);
    set_bit(&mut rel, REL_Y as usize);
    set_bit(&mut key, BTN_LEFT as usize);
    (ev, key, rel)
}

#[test]
fn ioctl_numbers_match_linux_uapi_for_aarch64_and_x86_64() {
    assert_eq!(EVIOCGID, 0x8008_4502);
    assert_eq!(EVIOCGRAB, 0x4004_4590);
    assert_eq!(eviocgname(128), 0x8080_4506);
    assert_eq!(eviocgprop(4), 0x8004_4509);
    assert_eq!(eviocgkey(96), 0x8060_4518);
    assert_eq!(eviocgbit(0, 4), 0x8004_4520);
    assert_eq!(eviocgbit(EV_KEY as u32, 96), 0x8060_4521);
    assert_eq!(eviocgbit(EV_REL as u32, 4), 0x8004_4522);
    assert_eq!(eviocgbit(EV_ABS as u32, 8), 0x8008_4523);
}

#[test]
fn classify_accepts_usb_and_bt_keyboard_mouse_and_combo() {
    let (props, abs, empty_rel) = ([0u8; 4], [0u8; 8], [0u8; 4]);
    let (kb_ev, kb_key) = make_full_kb_bits();
    assert_eq!(classify_caps(BUS_USB, &props, &kb_ev, &kb_key, &empty_rel, &abs), Some((ExternalInputBus::Usb, true, false)));
    assert_eq!(classify_caps(BUS_BLUETOOTH, &props, &kb_ev, &kb_key, &empty_rel, &abs), Some((ExternalInputBus::Bluetooth, true, false)));

    let (m_ev, m_key, m_rel) = make_mouse_bits();
    assert_eq!(classify_caps(BUS_USB, &props, &m_ev, &m_key, &m_rel, &abs), Some((ExternalInputBus::Usb, false, true)));

    let (mut combo_ev, mut combo_key) = (kb_ev, kb_key);
    set_bit(&mut combo_ev, EV_REL as usize);
    set_bit(&mut combo_key, BTN_LEFT as usize);
    assert_eq!(classify_caps(BUS_USB, &props, &combo_ev, &combo_key, &m_rel, &abs), Some((ExternalInputBus::Usb, true, true)));
}

#[test]
fn classify_rejects_internal_buses_touch_stylus_gamepad_and_consumer_keys() {
    let (props, abs, empty_rel) = ([0u8; 4], [0u8; 8], [0u8; 4]);
    let (kb_ev, kb_key) = make_full_kb_bits();
    let (m_ev, m_key, m_rel) = make_mouse_bits();

    // Layer 1: Reject BUS_HOST, BUS_I2C, BUS_SPI, BUS_VIRTUAL, BUS_I8042, etc.
    for bad_bus in [0x00u16, 0x01, 0x06, 0x11, 0x18, 0x19, 0x1c] {
        assert_eq!(classify_caps(bad_bus, &props, &kb_ev, &kb_key, &empty_rel, &abs), None);
        assert_eq!(classify_caps(bad_bus, &props, &m_ev, &m_key, &m_rel, &abs), None);
    }

    // Layer 2a: Reject INPUT_PROP_DIRECT (touchscreen / pen display) even on USB
    let mut direct_props = [0u8; 4];
    set_bit(&mut direct_props, INPUT_PROP_DIRECT);
    assert_eq!(classify_caps(BUS_USB, &direct_props, &m_ev, &m_key, &m_rel, &abs), None);

    // Layer 2b: Reject multi-touch ABS_MT_POSITION_X and ABS_MT_SLOT
    for mt_bit in [ABS_MT_POSITION_X, ABS_MT_SLOT] {
        let (mut mt_ev, mut mt_abs) = (m_ev, [0u8; 8]);
        set_bit(&mut mt_ev, EV_ABS as usize);
        set_bit(&mut mt_abs, mt_bit);
        assert_eq!(classify_caps(BUS_USB, &props, &mt_ev, &m_key, &m_rel, &mt_abs), None);
    }

    // Layer 2c: Reject stylus (BTN_TOOL_PEN) and gamepads (BTN_GAMEPAD / BTN_SOUTH)
    for excl_btn in [BTN_TOOL_PEN, BTN_GAMEPAD, BTN_SOUTH] {
        let mut excl_key = kb_key;
        set_bit(&mut excl_key, excl_btn);
        assert_eq!(classify_caps(BUS_BLUETOOTH, &props, &kb_ev, &excl_key, &empty_rel, &abs), None);
    }

    // Layer 3: Reject partial keyboards (consumer control / volume / shoulder triggers)
    let mut partial_key = kb_key;
    partial_key[KEY_SPACE / 8] &= !(1u8 << (KEY_SPACE % 8));
    assert_eq!(classify_caps(BUS_USB, &props, &kb_ev, &partial_key, &empty_rel, &abs), None);
    let mut missing_m = kb_key;
    missing_m[50 / 8] &= !(1u8 << (50 % 8));
    assert_eq!(classify_caps(BUS_USB, &props, &kb_ev, &missing_m, &empty_rel, &abs), None);

    // Layer 3: Reject REL-only mouse missing BTN_LEFT or REL_Y
    let mut no_left = [0u8; 96];
    set_bit(&mut no_left, BTN_RIGHT as usize);
    assert_eq!(classify_caps(BUS_USB, &props, &m_ev, &no_left, &m_rel, &abs), None);
    let mut only_x = [0u8; 4];
    set_bit(&mut only_x, REL_X as usize);
    assert_eq!(classify_caps(BUS_USB, &props, &m_ev, &m_key, &only_x, &abs), None);
    assert!(!test_bit(&only_x, 999));
}

#[test]
fn map_evdev_key_filters_repeat_and_bounds() {
    assert_eq!(map_evdev_key(1, 1), Some((1, true)));
    assert_eq!(map_evdev_key(247, 0), Some((247, false)));
    assert_eq!(map_evdev_key(30, 2), None); // drop kernel auto-repeat
    assert_eq!(map_evdev_key(30, -1), None);
    assert_eq!(map_evdev_key(0, 1), None);
    assert_eq!(map_evdev_key(248, 1), None);
    assert_eq!(map_evdev_key(BTN_LEFT, 1), None);
}

#[test]
fn map_evdev_button_maps_standard_x11_buttons_only() {
    assert_eq!(map_evdev_button(BTN_LEFT), Some(1));
    assert_eq!(map_evdev_button(BTN_MIDDLE), Some(2));
    assert_eq!(map_evdev_button(BTN_RIGHT), Some(3));
    assert_eq!(map_evdev_button(BTN_SIDE), Some(8));
    assert_eq!(map_evdev_button(BTN_EXTRA), Some(9));
    assert_eq!(map_evdev_button(BTN_FORWARD), Some(10));
    assert_eq!(map_evdev_button(0x116), None);
    assert_eq!(map_evdev_button(30), None);
}

#[test]
fn map_evdev_wheel_respects_hires_suppression_and_signs() {
    assert_eq!(map_evdev_wheel(REL_WHEEL_HI_RES, 120, true, false), Some((0, -1000)));
    assert_eq!(map_evdev_wheel(REL_WHEEL_HI_RES, -60, true, false), Some((0, 500)));
    assert_eq!(map_evdev_wheel(REL_WHEEL, 1, true, false), None);
    assert_eq!(map_evdev_wheel(REL_WHEEL, 1, false, false), Some((0, -1000)));
    assert_eq!(map_evdev_wheel(REL_WHEEL, -2, false, false), Some((0, 2000)));
    assert_eq!(map_evdev_wheel(REL_HWHEEL_HI_RES, 120, false, true), Some((1000, 0)));
    assert_eq!(map_evdev_wheel(REL_HWHEEL, 1, false, true), None);
    assert_eq!(map_evdev_wheel(REL_HWHEEL, -1, false, false), Some((-1000, 0)));
    assert!(map_evdev_wheel(REL_WHEEL_HI_RES, i32::MIN, true, false).is_some());
    assert_eq!(map_evdev_wheel(REL_X, 5, false, false), None);
}

#[test]
fn hotkey_tracker_is_order_independent_and_requires_simultaneous_hold() {
    let mut ht = HotkeyTracker::default();
    assert!(!ht.on_key(KEY_RIGHTCTRL, true));
    assert!(!ht.on_key(30, true));
    assert!(ht.on_key(KEY_RIGHTALT, true));
    assert!(!ht.on_key(KEY_RIGHTALT, false));
    assert!(!ht.on_key(KEY_RIGHTCTRL, false));

    assert!(!ht.on_key(KEY_RIGHTALT, true));
    assert!(ht.on_key(KEY_RIGHTCTRL, true));
    assert!(!ht.on_key(KEY_RIGHTCTRL, false));
    assert!(!ht.on_key(KEY_RIGHTALT, false));

    assert!(!ht.on_key(KEY_RIGHTCTRL, true));
    assert!(!ht.on_key(KEY_RIGHTCTRL, false));
    assert!(!ht.on_key(KEY_RIGHTALT, true));
}

#[test]
fn binary_evdev_packets_match_aegis_display_proto_layout() {
    let kp = encode_evdev_key(30, true);
    assert_eq!(u32::from_le_bytes([kp[0], kp[1], kp[2], kp[3]]), AEGIS_EVDEV_KEY);
    assert_eq!(u32::from_le_bytes([kp[4], kp[5], kp[6], kp[7]]), 4);
    assert_eq!((u16::from_le_bytes([kp[8], kp[9]]), kp[10], kp[11]), (30, 1, 0));

    let rp = encode_evdev_rel(-12, 34);
    assert_eq!(u32::from_le_bytes([rp[0], rp[1], rp[2], rp[3]]), AEGIS_EVDEV_REL);
    assert_eq!(u32::from_le_bytes([rp[4], rp[5], rp[6], rp[7]]), 8);
    assert_eq!(i32::from_le_bytes([rp[8], rp[9], rp[10], rp[11]]), -12);
    assert_eq!(i32::from_le_bytes([rp[12], rp[13], rp[14], rp[15]]), 34);

    let bp = encode_evdev_btn(8, false);
    assert_eq!(u32::from_le_bytes([bp[0], bp[1], bp[2], bp[3]]), AEGIS_EVDEV_BTN);
    assert_eq!(&bp[4..12], &[4, 0, 0, 0, 8, 0, 0, 0]);

    let sp = encode_evdev_scroll(1000, -1000);
    assert_eq!(u32::from_le_bytes([sp[0], sp[1], sp[2], sp[3]]), AEGIS_EVDEV_SCROLL);
    assert_eq!(i32::from_le_bytes([sp[8], sp[9], sp[10], sp[11]]), 1000);
    assert_eq!(i32::from_le_bytes([sp[12], sp[13], sp[14], sp[15]]), -1000);

    let relp = encode_evdev_release_all(AEGIS_EVDEV_RELEASE_HOTKEY);
    assert_eq!(u32::from_le_bytes([relp[0], relp[1], relp[2], relp[3]]), AEGIS_EVDEV_RELEASE_ALL);
    assert_eq!(&relp[4..12], &[4, 0, 0, 0, AEGIS_EVDEV_RELEASE_HOTKEY, 0, 0, 0]);
}

#[test]
fn external_input_manager_starts_inactive_and_release_is_idempotent() {
    let mgr = ExternalInputManager::new();
    let st = mgr.list_status();
    assert!(!st.active);
    assert_eq!((st.instance_id, st.grabbed_count), (None, 0));
    mgr.release_if_instance(1);
    mgr.release_all_urgent();
    let off = mgr.set_grab(1, "", false, true, true, None).unwrap();
    assert!(!off.active && off.grab_epoch == 0);
}
