//! Live Linux kernel integration test harness for `aegisd`'s production `landlock.rs`.
//! Compiled directly on `ubuntu-latest` (`x86_64-unknown-linux-gnu`) via `aegis-init` so CI
//! exercises real Linux Landlock syscalls (444/445/446) without duplicating `landlock.rs`.

#[cfg(any(target_os = "linux", target_os = "android"))]
#[allow(dead_code)]
#[path = "../../aegisd/src/landlock.rs"]
mod landlock;
