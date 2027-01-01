//! Milestone 2 (P1a): Hardened Single-Device `libusb` (`/dev/bus/usb/BBB/DDD`) + Stock
//! `cdc_acm` (`/dev/ttyACM*`) USB Passthrough Engine for Desktop Linux hosts.

pub(crate) mod classify;
pub(crate) mod inject;
pub(crate) mod monitor;
#[cfg(test)]
mod tests;

use aegis_proto::{UsbDetachOutcome, UsbDevicesSnapshot};
use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use self::classify::{
    is_valid_sysfs_id, is_valid_tty_acm_name, probe_single_usb_device, scan_usb_devices,
    ScannedUsbDevice,
};
use self::inject::{
    find_cgroup_rdev_holders, inject_usb_device, reconnect_host_usb_interfaces,
    terminate_rdev_holders, unlink_injected_nodes, vhangup_host_tty, InjectedNode,
};
use self::monitor::{UeventMonitor, UeventNotice};
use crate::sys::lock_or_recover;

#[derive(Debug, Clone)]
pub struct DesktopUsbTarget {
    pub instance_id: u32, pub leader_pid: i32, pub lane_a_uid: u32, pub cgroup_dir: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct UsbDevIdentity {
    pub bus: u16, pub devnum: u16, pub vendor_id: u16, pub product_id: u16, pub usb_rdev: libc::dev_t,
}

#[derive(Debug, Clone)]
pub(crate) struct UsbLease {
    pub(crate) sysfs_id: String, pub(crate) instance_id: u32, pub(crate) leader_pid: i32,
    pub(crate) cgroup_dir: String, pub(crate) id: UsbDevIdentity, pub(crate) dev_node: String,
    pub(crate) tty_nodes: Vec<String>, pub(crate) injected_nodes: Vec<InjectedNode>,
    pub(crate) num_interfaces: u32, pub(crate) nodes_removed: bool,
}

type Fingerprint = Vec<(String, u16, u16, u16, u16, Vec<String>)>;

pub struct UsbPassthroughManager {
    op_lock: Mutex<()>,
    leases: Mutex<HashMap<String, UsbLease>>,
    generation: AtomicU64,
    eligible_count: AtomicU32,
    last_fingerprint: Mutex<Fingerprint>,
    monitor: Mutex<Option<UeventMonitor>>,
}

impl Default for UsbPassthroughManager {
    fn default() -> Self { Self::new() }
}

impl UsbPassthroughManager {
    pub fn new() -> Self {
        Self {
            op_lock: Mutex::new(()), leases: Mutex::new(HashMap::new()),
            generation: AtomicU64::new(0), eligible_count: AtomicU32::new(0),
            last_fingerprint: Mutex::new(Vec::new()), monitor: Mutex::new(None),
        }
    }

    pub fn new_started() -> Arc<Self> {
        let mgr = Arc::new(Self::new());
        let _ = mgr.list_devices();
        match UeventMonitor::start(Arc::downgrade(&mgr)) {
            Ok(mon) => *lock_or_recover(&mgr.monitor) = Some(mon),
            Err(e) => eprintln!("[aegisd] warning: USB uevent monitor disabled: {e}"),
        }
        mgr
    }

    /// Lock-free telemetry piggybacked onto `ListInstances` (zero syscalls!).
    #[inline]
    pub fn telemetry_signal(&self) -> (u64, u32) {
        (self.generation.load(Ordering::Acquire), self.eligible_count.load(Ordering::Acquire))
    }

    pub fn list_devices(&self) -> UsbDevicesSnapshot { self.build_snapshot(scan_usb_devices(), false) }
    pub(crate) fn rescan_and_bump_generation(&self) { let _ = self.build_snapshot(scan_usb_devices(), true); }

    fn dev_identity(d: &ScannedUsbDevice) -> UsbDevIdentity {
        UsbDevIdentity {
            bus: d.info.bus, devnum: d.info.devnum, vendor_id: d.info.vendor_id,
            product_id: d.info.product_id, usb_rdev: d.usb_rdev,
        }
    }

    fn container_alive(leader_pid: i32) -> bool {
        leader_pid > 1 && Path::new(&format!("/proc/{leader_pid}")).exists()
    }

    fn build_snapshot(&self, mut scanned: Vec<ScannedUsbDevice>, force_bump: bool) -> UsbDevicesSnapshot {
        let by_id: HashMap<&str, &ScannedUsbDevice> =
            scanned.iter().map(|d| (d.info.sysfs_id.as_str(), d)).collect();
        let (mut evicted, mut stale_ttys, mut lease_changed) = (Vec::new(), Vec::new(), false);

        {
            let mut leases = lock_or_recover(&self.leases);
            let keys: Vec<String> = leases.keys().cloned().collect();
            for key in keys {
                let mut drop_lease = false;
                if let Some(lease) = leases.get_mut(&key) {
                    let same = by_id.get(key.as_str()).is_some_and(|d| Self::dev_identity(d) == lease.id);
                    if !Self::container_alive(lease.leader_pid) || !same {
                        drop_lease = true;
                    } else if let Some(dev) = by_id.get(key.as_str()) {
                        let mut removed = Vec::new();
                        lease.injected_nodes.retain(|n| {
                            if n.guest_path == lease.dev_node || dev.info.tty_nodes.contains(&n.guest_path) {
                                true
                            } else { removed.push(n.clone()); false }
                        });
                        if !removed.is_empty() {
                            lease.tty_nodes.retain(|t| dev.info.tty_nodes.contains(t));
                            stale_ttys.push((lease.leader_pid, removed));
                            lease_changed = true;
                        }
                    }
                }
                if drop_lease {
                    if let Some(l) = leases.remove(&key) { evicted.push(l); lease_changed = true; }
                }
            }
            for dev in &mut scanned {
                if let Some(lease) = leases.get(&dev.info.sysfs_id) {
                    dev.info.attached_instance_id = Some(lease.instance_id);
                    dev.info.attached_paths = if lease.nodes_removed { Vec::new() }
                        else { lease.injected_nodes.iter().map(|n| n.guest_path.clone()).collect() };
                }
            }
        }

        for l in evicted {
            unlink_injected_nodes(l.leader_pid, &l.injected_nodes);
        }
        for (lpid, nodes) in stale_ttys { unlink_injected_nodes(lpid, &nodes); }

        let fp: Fingerprint = scanned.iter().map(|d| {
            (d.info.sysfs_id.clone(), d.info.bus, d.info.devnum, d.info.vendor_id, d.info.product_id, d.info.tty_nodes.clone())
        }).collect();
        let fp_changed = {
            let mut prev = lock_or_recover(&self.last_fingerprint);
            if *prev != fp { *prev = fp; true } else { false }
        };
        self.eligible_count.store(scanned.len() as u32, Ordering::Release);
        if force_bump || lease_changed || fp_changed { self.generation.fetch_add(1, Ordering::AcqRel); }
        UsbDevicesSnapshot {
            generation: self.generation.load(Ordering::Acquire),
            devices: scanned.into_iter().map(|d| d.info).collect(),
        }
    }

    /// Sub-5ms fast eviction path invoked directly by `NETLINK_KOBJECT_UEVENT` on `ACTION=remove`.
    pub(crate) fn on_usb_device_removed(&self, notice: &UeventNotice) {
        if notice.subsystem == "tty" {
            if !is_valid_tty_acm_name(&notice.devname) { return; }
            let tty_path = format!("/dev/{}", notice.devname);
            let mut to_unlink = Vec::new();
            for lease in lock_or_recover(&self.leases).values_mut() {
                if let Some(pos) = lease.injected_nodes.iter().position(|n| n.guest_path == tty_path) {
                    to_unlink.push((lease.leader_pid, lease.injected_nodes.remove(pos)));
                    lease.tty_nodes.retain(|t| t != &tty_path);
                }
            }
            if !to_unlink.is_empty() {
                for (lpid, node) in to_unlink { unlink_injected_nodes(lpid, &[node]); }
                self.generation.fetch_add(1, Ordering::AcqRel);
            }
            return;
        }
        let whole_dev = notice.devtype == "usb_device"
            || notice.devname.starts_with("bus/usb/")
            || notice.sysfs_id.as_deref().is_some_and(|id| !Path::new(&format!("/sys/bus/usb/devices/{id}")).exists());
        if !whole_dev { return; }
        let dev_node = (!notice.devname.is_empty()).then(|| format!("/dev/{}", notice.devname));
        let evicted = {
            let mut leases = lock_or_recover(&self.leases);
            let key = notice
                .sysfs_id.as_deref().filter(|id| leases.contains_key(*id)).map(str::to_owned)
                .or_else(|| dev_node.as_deref().and_then(|dn| leases.iter().find(|(_, l)| l.dev_node == dn).map(|(k, _)| k.clone())));
            key.and_then(|k| leases.remove(&k))
        };
        if let Some(l) = evicted {
            unlink_injected_nodes(l.leader_pid, &l.injected_nodes);
            self.generation.fetch_add(1, Ordering::AcqRel);
        }
    }

    pub(crate) fn check_attach_policy(
        leases: &HashMap<String, UsbLease>,
        instance_id: u32,
        leader_pid: i32,
        sysfs_id: &str,
        id: UsbDevIdentity,
    ) -> Result<bool, (String, String)> {
        if let Some(ex) = leases.get(sysfs_id) {
            if ex.instance_id == instance_id {
                if ex.nodes_removed {
                    return Err(("USB_BUSY".into(), format!("USB device '{sysfs_id}' is pending detach while processes hold open FDs")));
                }
                if ex.leader_pid == leader_pid && ex.id == id { return Ok(true); }
            } else {
                return Err(("USB_BUSY".into(), format!("USB device '{sysfs_id}' is exclusively attached to instance {}", ex.instance_id)));
            }
        }
        if let Some(other) = leases.values().find(|l| l.sysfs_id != sysfs_id && l.id.usb_rdev == id.usb_rdev) {
            return Err(("USB_BUSY".into(), format!("USB device node is already leased by instance {}", other.instance_id)));
        }
        Ok(false)
    }

    pub fn attach_device(&self, target: DesktopUsbTarget, sysfs_id: &str) -> Result<UsbDevicesSnapshot, (String, String)> {
        if !is_valid_sysfs_id(sysfs_id) { return Err(("USB_ERR".into(), format!("invalid USB sysfs_id '{sysfs_id}'"))); }
        let _op = lock_or_recover(&self.op_lock);
        let scanned = probe_single_usb_device(sysfs_id)
            .ok_or_else(|| ("USB_ERR".into(), format!("USB device '{sysfs_id}' not found or blocked by safety allowlist")))?;
        let id = Self::dev_identity(&scanned);

        let mut stale = None;
        {
            let mut leases = lock_or_recover(&self.leases);
            if let Some(ex) = leases.get(sysfs_id) {
                if !Self::container_alive(ex.leader_pid) || ex.id != id { stale = leases.remove(sysfs_id); }
            }
            if Self::check_attach_policy(&leases, target.instance_id, target.leader_pid, sysfs_id, id)? {
                drop(leases);
                return Ok(self.list_devices());
            }
        }
        if let Some(s) = stale { unlink_injected_nodes(s.leader_pid, &s.injected_nodes); }

        let (injected_nodes, tty_nodes) = inject_usb_device(&target, &scanned).map_err(|e| ("USB_ERR".into(), e))?;
        if probe_single_usb_device(sysfs_id).is_none_or(|d| Self::dev_identity(&d) != id) {
            unlink_injected_nodes(target.leader_pid, &injected_nodes);
            return Err(("USB_ERR".into(), format!("USB device '{sysfs_id}' disconnected during attach")));
        }
        lock_or_recover(&self.leases).insert(sysfs_id.to_string(), UsbLease {
            sysfs_id: sysfs_id.to_string(), instance_id: target.instance_id,
            leader_pid: target.leader_pid, cgroup_dir: target.cgroup_dir, id,
            dev_node: scanned.info.dev_node, tty_nodes, injected_nodes,
            num_interfaces: scanned.num_interfaces, nodes_removed: false,
        });
        self.generation.fetch_add(1, Ordering::AcqRel);
        Ok(self.list_devices())
    }

    pub fn detach_device(&self, instance_id: u32, sysfs_id: &str, force_kill_holders: bool) -> Result<UsbDetachOutcome, (String, String)> {
        if !is_valid_sysfs_id(sysfs_id) { return Err(("USB_ERR".into(), format!("invalid USB sysfs_id '{sysfs_id}'"))); }
        let _op = lock_or_recover(&self.op_lock);
        let lease = {
            let leases = lock_or_recover(&self.leases);
            match leases.get(sysfs_id) {
                None => {
                    drop(leases);
                    return Ok(UsbDetachOutcome {
                        sysfs_id: sysfs_id.to_string(), detached: true, nodes_removed: true,
                        active_holders: Vec::new(), snapshot: self.list_devices(),
                    });
                }
                Some(l) if l.instance_id != instance_id => {
                    return Err(("USB_BUSY".into(), format!("USB device '{sysfs_id}' is attached to instance {}, not {instance_id}", l.instance_id)));
                }
                Some(l) => l.clone(),
            }
        };

        unlink_injected_nodes(lease.leader_pid, &lease.injected_nodes);
        for tty in &lease.tty_nodes { vhangup_host_tty(tty); }
        let holders = find_cgroup_rdev_holders(&lease.cgroup_dir, lease.leader_pid, lease.id.usb_rdev);
        if !holders.is_empty() && !force_kill_holders {
            if let Some(l) = lock_or_recover(&self.leases).get_mut(sysfs_id) { l.nodes_removed = true; }
            self.generation.fetch_add(1, Ordering::AcqRel);
            return Ok(UsbDetachOutcome {
                sysfs_id: sysfs_id.to_string(), detached: false, nodes_removed: true,
                active_holders: holders, snapshot: self.list_devices(),
            });
        }
        if !holders.is_empty() {
            terminate_rdev_holders(&lease.cgroup_dir, lease.leader_pid, lease.id.usb_rdev);
        }
        reconnect_host_usb_interfaces(&lease.dev_node, lease.num_interfaces);
        lock_or_recover(&self.leases).remove(sysfs_id);
        self.generation.fetch_add(1, Ordering::AcqRel);
        Ok(UsbDetachOutcome {
            sysfs_id: sysfs_id.to_string(), detached: true, nodes_removed: true,
            active_holders: Vec::new(), snapshot: self.list_devices(),
        })
    }

    fn teardown_leases(&self, drained: Vec<UsbLease>, force_kill_holders: bool) {
        if drained.is_empty() { return; }
        for l in drained {
            unlink_injected_nodes(l.leader_pid, &l.injected_nodes);
            for tty in &l.tty_nodes { vhangup_host_tty(tty); }
            if force_kill_holders { terminate_rdev_holders(&l.cgroup_dir, l.leader_pid, l.id.usb_rdev); }
            reconnect_host_usb_interfaces(&l.dev_node, l.num_interfaces);
        }
        self.generation.fetch_add(1, Ordering::AcqRel);
    }

    pub fn release_for_instance(&self, instance_id: u32, force_kill_holders: bool) {
        let _op = lock_or_recover(&self.op_lock);
        let drained: Vec<UsbLease> = {
            let mut leases = lock_or_recover(&self.leases);
            let keys: Vec<String> = leases.iter().filter(|(_, l)| l.instance_id == instance_id).map(|(k, _)| k.clone()).collect();
            keys.into_iter().filter_map(|k| leases.remove(&k)).collect()
        };
        self.teardown_leases(drained, force_kill_holders);
    }

    pub fn release_all(&self, force_kill_holders: bool) {
        let _op = lock_or_recover(&self.op_lock);
        let drained: Vec<UsbLease> = lock_or_recover(&self.leases).drain().map(|(_, v)| v).collect();
        self.teardown_leases(drained, force_kill_holders);
    }
}

impl Drop for UsbPassthroughManager {
    fn drop(&mut self) {
        if let Some(mut mon) = lock_or_recover(&self.monitor).take() { mon.stop(); }
        self.release_all(true);
    }
}
