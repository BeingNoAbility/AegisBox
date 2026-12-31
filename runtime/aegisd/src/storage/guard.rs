//! Low-overhead Runtime Host `/data` Storage Reserve Guard.
//!
//! - Consumes **0 wakeups while idle**: blocks on a `Condvar` whenever `running_count == 0`.
//! - While at least one instance is running, samples `statvfs("/data")` every 5 seconds (~2µs):
//!   - Tier 1 (`avail < reserve + 2 GiB`): flags `host_low_storage` and triggers an online
//!     `FITRIM(minlen = 1 MiB)` across running instances at most once per 60 seconds.
//!   - Tier 2 (`avail < reserve`, keeping >= max(8 GiB, 10%) for Android): atomically calls
//!     `cgroup.freeze` (`< 1ms`) on all running instances and sets `storage_guard_frozen = true`,
//!     preventing F2FS `ENOSPC` -> guest `ext4` `jbd2` `errors=remount-ro` corruption!

use aegis_proto::{host_data_reserve_bytes, HOST_DATA_LOW_WARNING_BUFFER_BYTES};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crate::container::ContainerRuntime;
use crate::probe::statvfs_data;
use crate::sys::{lock_or_recover, wait_or_recover, wait_timeout_or_recover};

const GUARD_POLL_INTERVAL: Duration = Duration::from_secs(5);
const TIER1_TRIM_COOLDOWN: Duration = Duration::from_secs(60);
const AUTO_TRIM_MINLEN_BYTES: u64 = 1024 * 1024; // 1 MiB

pub fn spawn_storage_guard(runtime: Arc<ContainerRuntime>, shutdown: Arc<AtomicBool>) {
    let _ = thread::Builder::new()
        .name("storage-guard".into())
        .spawn(move || {
            let mut last_auto_trim: Option<Instant> = None;

            while !shutdown.load(Ordering::Relaxed) {
                let has_running = runtime.has_running_non_frozen_instances();
                if !has_running {
                    // Refresh low-storage flag once before sleeping indefinitely until an instance starts.
                    let (total, avail) = statvfs_data();
                    let reserve = host_data_reserve_bytes(total);
                    let low = total > 0
                        && avail < reserve.saturating_add(HOST_DATA_LOW_WARNING_BUFFER_BYTES);
                    runtime.host_low_storage.store(low, Ordering::Relaxed);

                    let (lock, cvar) = &*runtime.storage_guard_wake;
                    let mut guard = lock_or_recover(lock);
                    if !shutdown.load(Ordering::Relaxed)
                        && !runtime.has_running_non_frozen_instances()
                    {
                        *guard = false;
                        while !*guard && !shutdown.load(Ordering::Relaxed) {
                            guard = wait_or_recover(cvar, guard);
                        }
                    }
                    continue;
                }

                let (total, avail) = statvfs_data();
                if total > 0 {
                    let reserve = host_data_reserve_bytes(total);
                    let warn_threshold = reserve.saturating_add(HOST_DATA_LOW_WARNING_BUFFER_BYTES);
                    if avail < reserve {
                        runtime.host_low_storage.store(true, Ordering::Relaxed);
                        let frozen = runtime.freeze_running_for_storage_guard();
                        if frozen > 0 {
                            eprintln!(
                                "[aegisd] STORAGE GUARD TIER-2: host /data avail={} MiB < reserve={} MiB; atomically froze {} running instance(s)!",
                                avail / (1024 * 1024),
                                reserve / (1024 * 1024),
                                frozen
                            );
                        }
                    } else if avail < warn_threshold {
                        runtime.host_low_storage.store(true, Ordering::Relaxed);
                        let cooldown_ok = last_auto_trim
                            .map(|t| t.elapsed() >= TIER1_TRIM_COOLDOWN)
                            .unwrap_or(true);
                        if cooldown_ok {
                            last_auto_trim = Some(Instant::now());
                            let reclaimed =
                                runtime.auto_trim_running_instances(AUTO_TRIM_MINLEN_BYTES);
                            if reclaimed > 0 {
                                eprintln!(
                                    "[aegisd] STORAGE GUARD TIER-1: auto-trimmed {} MiB from running instances",
                                    reclaimed / (1024 * 1024)
                                );
                            }
                        }
                    } else {
                        runtime.host_low_storage.store(false, Ordering::Relaxed);
                    }
                }

                let (lock, cvar) = &*runtime.storage_guard_wake;
                let guard = lock_or_recover(lock);
                if !shutdown.load(Ordering::Relaxed) {
                    let _ = wait_timeout_or_recover(cvar, guard, GUARD_POLL_INTERVAL);
                }
            }
        });
}
